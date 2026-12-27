package io.github.kasuganobot.stream.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Observe durable snapshots without replacing good data with defaults after an I/O failure.
 * In particular, an unavailable disk must not look like the user logged out or cleared history.
 * Local writes publish their own settled values while holding [writeMutex].
 */
internal fun DataStore<Preferences>.observePreferences(
    scope: CoroutineScope,
    writeMutex: Mutex,
    preload: Boolean,
    applySnapshot: (Preferences) -> Unit
): CompletableDeferred<Unit> {
    val loaded = CompletableDeferred<Unit>()
    if (preload) {
        runCatching {
            runBlocking(Dispatchers.IO) { withTimeoutOrNull(500L) { data.first() } }
        }.getOrNull()?.let {
            applySnapshot(it)
            loaded.complete(Unit)
        }
    }
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        var backoffMs = 1_000L
        var recovering = false
        flow { emitAll(data) }
            .onEach { snapshot ->
                if (recovering) {
                    // An export or a partial local write can hold the mutex during the
                    // only successful notification after an I/O failure. Wait and read
                    // the current store so that an intervening write cannot be undone.
                    writeMutex.withLock { applySnapshot(data.first()) }
                    recovering = false
                } else if (!loaded.isCompleted) {
                    writeMutex.withLock {
                        applySnapshot(snapshot)
                        loaded.complete(Unit)
                    }
                } else if (!writeMutex.isLocked) {
                    writeMutex.withLock {
                        // Ignore delayed notifications superseded by a more recent local write.
                        val settled = withTimeoutOrNull(50L) { data.first() } ?: snapshot
                        applySnapshot(settled)
                    }
                }
                backoffMs = 1_000L
            }
            .retryWhen { cause, _ ->
                if (cause !is IOException) return@retryWhen false
                recovering = true
                // First launch can still proceed with defaults. Never persist them here.
                loaded.complete(Unit)
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                true
            }
            .collect {}
    }
    return loaded
}
