package io.github.kasuganobot.stream.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Reports changes only for the current transport. A delayed callback or finally block from a
 * previous attempt must not change the status after a reconnect or a user-initiated disconnect.
 * Use the client's own lock so replacing a transport and invalidating its callbacks are atomic.
 */
internal class DanmakuConnectionEvents(
    private val lock: Any,
    private val events: MutableSharedFlow<DanmakuEvent>
) {
    private var current: Any? = null
    private var online = false

    fun begin(source: Any): Unit = synchronized(lock) {
        if (current !== source) {
            clear()
            current = source
        }
    }

    fun connected(source: Any): Unit = synchronized(lock) {
        if (current === source && !online) {
            online = true
            events.tryEmit(DanmakuEvent.Connected)
        }
    }

    fun end(source: Any): Unit = synchronized(lock) {
        if (current === source) clear()
    }

    fun stop(): Unit = synchronized(lock) { clear() }

    private fun clear() {
        current = null
        if (online) {
            online = false
            events.tryEmit(DanmakuEvent.Disconnected)
        }
    }
}
