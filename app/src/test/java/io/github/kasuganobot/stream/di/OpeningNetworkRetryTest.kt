package io.github.kasuganobot.stream.di

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpeningNetworkRetryTest {
    private val foreground = MutableStateFlow(true)

    @Test
    fun coldDnsFailureUsesTheNewPathOnceEvenIfValidationArrivedBeforeFailure() = runTest {
        for (early in listOf(false, true)) {
            val network = MutableStateFlow<String?>(null)
            val waiting = mutableListOf<Boolean>()
            var calls = 0
            val result = async {
                loadOnOpeningNetwork(network, foreground, { true }, { waiting.add(it) }) {
                    if (++calls == 1) {
                        if (early) network.value = "wifi"
                        Result.failure(UnknownHostException())
                    } else Result.success("room")
                }
            }
            advanceTimeBy(1_999)
            assertEquals(listOf(true), waiting)
            assertEquals(1, calls)
            if (!early) {
                advanceTimeBy(3_000)
                assertFalse(result.isCompleted)
                network.value = "mobile"
            }
            assertEquals("room", result.await().getOrThrow())
            assertEquals(listOf(true, false), waiting)
            network.value = "ethernet"
            advanceUntilIdle()
            assertEquals(2, calls)
        }
    }

    @Test
    fun timeLimitStopAndCancellationNeverReviveTheRoom() = runTest {
        for (end in listOf("stop", "close", "timeout")) {
            val network = MutableStateFlow<String?>(null)
            val waiting = mutableListOf<Boolean>()
            var calls = 0
            var requested = true
            val failure = NoRouteToHostException()
            val result = async {
                loadOnOpeningNetwork<String>(network, foreground, { requested }, { waiting.add(it) }) {
                    calls++
                    Result.failure(failure)
                }
            }
            advanceTimeBy(11_999)
            assertFalse(result.isCompleted)
            when (end) {
                "stop" -> requested = false
                "close" -> result.cancelAndJoin()
                "timeout" -> {
                    advanceTimeBy(1)
                    runCurrent()
                    assertTrue(result.isCompleted)
                }
            }
            network.value = "wifi"
            advanceUntilIdle()
            if (end == "close") assertTrue(result.isCancelled)
            else assertSame(failure, result.await().exceptionOrNull())
            assertEquals(1, calls)
            assertEquals(listOf(true, false), waiting)
            assertEquals(0, network.subscriptionCount.value)
        }
    }

    @Test
    fun unchangedNetworkBusinessErrorsAndCancellationSkipWaiting() = runTest {
        for (cause in listOf(UnknownHostException(), IllegalStateException("offline"), CancellationException())) {
            val network = MutableStateFlow(if (cause is UnknownHostException) "wifi" else null)
            var calls = 0
            val result = runCatching {
                loadOnOpeningNetwork<Unit>(network, foreground, { true }, { error("unexpected wait") }) {
                    calls++
                    Result.failure(cause)
                }.getOrThrow()
            }
            assertSame(cause, result.exceptionOrNull())
            assertEquals(1, calls)
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun lostNetworkDuringLookupAndFailedRetryAreBounded() = runTest {
        val network = MutableStateFlow<String?>("wifi")
        var calls = 0
        val second = UnknownHostException()
        val response = async {
            loadOnOpeningNetwork<Unit>(network, foreground, { true }, {}) {
                if (++calls == 1) {
                    network.value = null
                    Result.failure(ConnectException())
                } else Result.failure(second)
            }
        }
        advanceTimeBy(3_000)
        network.value = "mobile"
        assertSame(second, response.await().exceptionOrNull())
        assertEquals(2, calls)
        assertEquals(0, network.subscriptionCount.value)
    }

    @Test
    fun returningFromSettingsWithinTheDeadlineResumesExactlyOnceOnlyWhileVisible() = runTest {
        for (comeBack in listOf(true, false)) {
            val network = MutableStateFlow<String?>(null)
            foreground.value = false
            var calls = 0
            val result = async {
                loadOnOpeningNetwork(network, foreground, { true }, {}) {
                    if (++calls == 1) Result.failure(UnknownHostException())
                    else Result.success("live")
                }
            }
            advanceTimeBy(3_000)
            network.value = "wifi"
            advanceTimeBy(2_000)
            assertEquals(1, calls)
            assertFalse(result.isCompleted)
            if (comeBack) {
                network.value = null
                foreground.value = true
                advanceTimeBy(500)
                assertEquals(1, calls)
                network.value = "mobile"
            }
            advanceUntilIdle()
            foreground.value = true
            assertEquals(comeBack, result.await().isSuccess)
            assertEquals(if (comeBack) 2 else 1, calls)
            assertEquals(0, foreground.subscriptionCount.value)
        }
    }
}
