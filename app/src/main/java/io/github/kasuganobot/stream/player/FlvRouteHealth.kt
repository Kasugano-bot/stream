package io.github.kasuganobot.stream.player

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlayableStream
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Per player and default network. Never cache signed URLs, redirects or headers across rooms. */
internal class FlvRouteHealth(private val nowMs: () -> Long) {
    private class Failure(val atMs: Long, val repeated: Boolean)
    private val failures = LinkedHashMap<Pair<Platform, String>, Failure>()

    @Volatile var network = Any()
        private set

    @Synchronized
    fun networkChanged() {
        network = Any()
        failures.clear()
    }

    @Synchronized
    fun rejected(token: Any, platform: Platform, host: String) {
        if (token !== network) return
        val key = platform to host
        val now = nowMs()
        val prior = failures.remove(key)
        if (failures.size == MAX_HOSTS) failures.remove(failures.keys.first())
        failures[key] = Failure(now, prior != null && now - prior.atMs in 0L until COOLDOWN_MS)
    }

    @Synchronized
    fun succeeded(token: Any, platform: Platform, host: String) {
        if (token === network) failures.remove(platform to host)
    }

    @Synchronized
    fun deprioritized(platform: Platform): Set<String> {
        if (failures.isEmpty()) return emptySet()
        val now = nowMs()
        return buildSet {
            for ((key, failure) in failures) {
                if (key.first == platform && failure.repeated && now - failure.atMs in 0L until COOLDOWN_MS) {
                    add(key.second)
                }
            }
        }
    }

    private companion object {
        const val MAX_HOSTS = 16
        const val COOLDOWN_MS = 120_000L
    }
}

/** Owned by one MediaSource. Only a connection actually handed to playback can win a reopen. */
internal class FlvSourceRoutes(
    val health: FlvRouteHealth,
    val manualSelection: Boolean = false
) {
    class Active(val stream: PlayableStream, val requested: String, val network: Any)

    // Media3 may retry a failed open on several DataSources. Spend one lookup for an
    // expired list until a new source activates, the network changes or the owner retries.
    private val expiryLookup = AtomicReference<Any?>(null)

    @Volatile var active: Active? = null
        set(value) {
            field = value
            expiryLookup.set(null)
        }

    fun claimExpiryLookup(): Boolean {
        val network = health.network
        return expiryLookup.getAndSet(network) !== network
    }
}

// Keep the original absolute deadline. Relative TTLs (Douyu) and issuance times (wsTime)
// must not turn into a new expiry each time the video track is re-enabled.
internal fun flvDeadline(stream: PlayableStream, url: String): Long {
    val perUrl = when (stream.platform) {
        Platform.BILIBILI -> url.toHttpUrlOrNull()?.queryParameter("expires")?.let { it.toLongOrNull() ?: 0L }
        Platform.DOUYIN, Platform.KUAISHOU -> url.toHttpUrlOrNull()?.let { parsed ->
            val raw = (parsed.queryParameter("expire") ?: parsed.queryParameter("expires"))
                ?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return@let null
            when (raw.length) {
                8 -> raw.toLongOrNull(16)
                13 -> raw.toLongOrNull()?.div(1_000L)
                else -> raw.toLongOrNull()
            }?.takeIf { it in 1_000_000_001L..4_500_000_000L }
        }
        else -> null
    }
    // The extractor derives stream.expiresAtEpochSec from the selected URL. A backup
    // with an explicit timestamp can outlive that URL, as well as expire before it.
    return perUrl ?: stream.expiresAtEpochSec ?: Long.MAX_VALUE
}
