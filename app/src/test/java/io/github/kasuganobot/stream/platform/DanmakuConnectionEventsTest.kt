package io.github.kasuganobot.stream.platform

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuEvent.Connected
import io.github.kasuganobot.stream.core.model.DanmakuEvent.Disconnected
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class DanmakuConnectionEventsTest {
    private val events = MutableSharedFlow<DanmakuEvent>(replay = 16)
    private val connection = DanmakuConnectionEvents(Any(), events)

    @Test
    fun shortLivedHandshakesBackOffAndStableConnectionsResetTheDelay() {
        var clock = 0L
        val backoff = DanmakuReconnectBackoff(2_000) { clock }
        val delays = List(6) {
            backoff.opened()
            clock += 1_000L
            backoff.nextDelayMs()
        }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), delays)
        backoff.opened()
        clock += 15_000L
        assertEquals(2_000L, backoff.nextDelayMs())
        backoff.reset()
        assertEquals(0, backoff.attempts)
        assertEquals(100L, backoff.nextDelayMs(fastFailoverMs = 100L))
        assertEquals(4_000L, backoff.nextDelayMs())
    }

    @Test
    fun failedHandshakeAndLateCallbacksDoNotReportAConnection() {
        val failed = Any()
        connection.begin(failed)
        connection.end(failed)
        connection.connected(failed)
        connection.stop()
        assertEquals(emptyList<DanmakuEvent>(), events.replayCache)
    }

    @Test
    fun reconnectAndStopPublishEachTransitionOnceDespiteStaleCallbacks() {
        val first = Any()
        val second = Any()
        connection.begin(first)
        connection.connected(first)
        connection.connected(first)
        connection.end(first)
        connection.end(first)
        connection.begin(second)
        connection.connected(first)
        assertEquals(listOf(Connected, Disconnected), events.replayCache)

        connection.connected(second)
        connection.end(first)
        assertEquals(listOf(Connected, Disconnected, Connected), events.replayCache)

        connection.stop()
        connection.end(second)
        connection.connected(second)
        connection.stop()
        assertEquals(listOf(Connected, Disconnected, Connected, Disconnected), events.replayCache)
    }
}
