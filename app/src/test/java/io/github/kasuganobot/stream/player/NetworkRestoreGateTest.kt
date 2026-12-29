package io.github.kasuganobot.stream.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkRestoreGateTest {
    private class Playback(scope: CoroutineScope) {
        var pending = true
        var attempts = 0
        val gate = NetworkRestoreGate<String>(scope, { pending }) {
            check(pending)
            pending = false
            attempts++
        }

        fun fail() {
            pending = true
            gate.waiting()
        }
    }

    @Test
    fun validationDoesNotWaitForTheTimerOrRepeatOnAnUnchangedNetwork() = runTest {
        val player = Playback(this)
        player.gate.available("wifi")
        advanceTimeBy(300)
        player.gate.validationChanged("wifi", true)
        assertEquals(1, player.attempts)
        player.fail()
        player.gate.available("wifi")
        player.gate.validationChanged("wifi", true)
        advanceUntilIdle()
        assertEquals(1, player.attempts)
    }

    @Test
    fun neverValidatedNetworkGetsOneFallbackEvenWithDuplicateEvents() = runTest {
        val player = Playback(this)
        player.gate.available("wifi")
        advanceTimeBy(700)
        player.gate.available("wifi")
        player.gate.validationChanged("wifi", false)
        advanceTimeBy(799)
        runCurrent()
        assertEquals(0, player.attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, player.attempts)
        player.fail()
        player.gate.available("wifi")
        advanceTimeBy(60_000)
        assertEquals(1, player.attempts)
        player.gate.validationChanged("wifi", true)
        assertEquals(2, player.attempts)
    }

    @Test
    fun validationDuringFallbackIsConsumedOnlyAfterFailureAndNeverReentersStop() = runTest {
        val player = Playback(this)
        player.gate.available("wifi")
        advanceTimeBy(1_600)
        player.gate.validationChanged("wifi", true)
        runCurrent()
        assertEquals(1, player.attempts)
        player.fail()
        player.gate.waiting()
        assertEquals(1, player.attempts)
        runCurrent()
        assertEquals(2, player.attempts)
        player.fail()
        player.gate.validationChanged("wifi", true)
        advanceUntilIdle()
        assertEquals(2, player.attempts)
    }

    @Test
    fun pauseStopRoomChangeOrReadyInvalidatesTimerAndQueuedReplay() = runTest {
        for (duringReplay in listOf(false, true)) {
            val player = Playback(this)
            player.gate.available("wifi")
            if (duringReplay) {
                advanceTimeBy(1_600)
                player.gate.validationChanged("wifi", true)
                player.fail()
            } else advanceTimeBy(1_400)
            val before = player.attempts
            player.gate.reset()
            // A different room may already have a new network wait by the old deadline.
            player.fail()
            advanceUntilIdle()
            assertEquals(before, player.attempts)
            // READY resets playback work, not the identity of the current default route.
            player.gate.validationChanged("wifi", false)
            player.gate.validationChanged("wifi", true)
            assertEquals(before + 1, player.attempts)
        }
    }

    @Test
    fun lossOrReplacementCancelsOldWorkAndIgnoresLateValidation() = runTest {
        val player = Playback(this)
        player.gate.available("wifi")
        advanceTimeBy(1_400)
        player.gate.available("mobile")
        player.gate.lost("wifi")
        player.gate.validationChanged("wifi", true)
        advanceTimeBy(1_499)
        runCurrent()
        assertEquals(0, player.attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, player.attempts)
        player.gate.validationChanged("mobile", true)
        player.fail()
        player.gate.lost("mobile")
        player.gate.validationChanged("mobile", true)
        advanceUntilIdle()
        assertEquals(1, player.attempts)
        player.gate.available("mobile")
        player.gate.validationChanged("mobile", true)
        assertEquals(2, player.attempts)
    }

    @Test
    fun validatedReplacementWaitsForEitherKindOfAttemptToFailAndIsConsumedOnce() = runTest {
        for (wasValidated in listOf(false, true)) {
            for (lostFirst in listOf(false, true)) {
                val player = Playback(this)
                player.gate.available("wifi")
                if (wasValidated) player.gate.validationChanged("wifi", true)
                advanceTimeBy(1_500)
                runCurrent()
                assertEquals(1, player.attempts)
                if (lostFirst) player.gate.lost("wifi")
                player.gate.available("mobile")
                if (!lostFirst) player.gate.lost("wifi")
                player.gate.validationChanged("mobile", true)
                player.gate.validationChanged("wifi", true)
                advanceUntilIdle()
                assertEquals(1, player.attempts)
                player.fail()
                player.gate.waiting()
                assertEquals(1, player.attempts)
                runCurrent()
                assertEquals(2, player.attempts)
                player.fail()
                player.gate.validationChanged("mobile", true)
                advanceUntilIdle()
                assertEquals(2, player.attempts)
            }
        }
    }

    @Test
    fun lostRouteAndResetCannotTransferAQueuedValidationToAnotherRequest() = runTest {
        for (reset in listOf(false, true)) {
            val player = Playback(this)
            player.gate.available("wifi")
            player.gate.validationChanged("wifi", true)
            player.gate.available("mobile")
            player.gate.validationChanged("mobile", true)
            if (reset) player.gate.reset() else player.gate.lost("mobile")
            player.fail()
            advanceUntilIdle()
            assertEquals(1, player.attempts)
            player.gate.available("vpn")
            player.gate.validationChanged("vpn", true)
            assertEquals(2, player.attempts)
        }
    }

    @Test
    fun onlyTheLatestReplacementCanOfferOneUnvalidatedFallback() = runTest {
        val player = Playback(this)
        player.gate.available("wifi")
        player.gate.validationChanged("wifi", true)
        player.gate.available("mobile")
        player.gate.validationChanged("mobile", true)
        player.gate.available("vpn")
        advanceTimeBy(1_501)
        assertEquals(1, player.attempts)
        player.fail()
        runCurrent()
        assertEquals(2, player.attempts)
        player.fail()
        player.gate.validationChanged("mobile", true)
        advanceTimeBy(60_000)
        assertEquals(2, player.attempts)
    }

    @Test
    fun healthyPlaybackManualRecoveryAndCancelledOwnerCannotBeRestarted() = runTest {
        val owner = Job()
        val player = Playback(CoroutineScope(coroutineContext + owner))
        player.pending = false
        player.gate.available("wifi")
        player.gate.validationChanged("wifi", true)
        player.fail()
        player.gate.available("mobile")
        player.pending = false
        advanceTimeBy(2_000)
        player.fail()
        player.gate.available("vpn")
        owner.cancel()
        player.gate.validationChanged("vpn", true)
        advanceUntilIdle()
        assertEquals(0, player.attempts)
    }
}
