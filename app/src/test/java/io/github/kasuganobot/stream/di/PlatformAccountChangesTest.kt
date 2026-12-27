package io.github.kasuganobot.stream.di

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformAccountChangesTest {
    private val changes = PlatformAccountChanges()

    @Test
    fun laterSaveWinsEvenWhenFirstAccountFinishesEnrichmentLast() = runBlocking {
        val writes = mutableListOf<String>()
        val slow = changes.begin()
        val enrichment = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            enrichment.await()
            slow.write { writes.add("old") }
        }
        changes.begin().write { writes.add("new") }
        enrichment.complete(Unit)
        first.join()
        assertTrue(first.isCancelled)
        assertEquals(listOf("new"), writes)
    }

    @Test
    fun logoutInvalidatesBothPendingQrPollAndPendingManualSave() = runBlocking {
        val saving = changes.begin()
        val polling = changes.version
        val writes = mutableListOf<String>()
        changes.begin().write { writes.add("logout") }
        val save = launch { saving.write { writes.add("save") } }
        val qr = launch { changes.confirmQr(polling).write { writes.add("qr") } }
        save.join()
        qr.join()
        assertTrue(save.isCancelled)
        assertTrue(qr.isCancelled)
        assertEquals(listOf("logout"), writes)
    }

    @Test
    fun qrSummaryAndRoomRefreshAreSuppressedAfterAnotherAccountIsSelected() = runBlocking {
        val writes = mutableListOf<String>()
        val qr = changes.confirmQr(changes.version)
        qr.write { writes.add("qr") }
        changes.begin().write { writes.add("new") }
        val delayed = launch { qr.write { writes.add("old summary") } }
        delayed.join()
        assertTrue(delayed.isCancelled)
        assertTrue(runCatching { qr.ensureCurrent() }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("qr", "new"), writes)
    }

    @Test
    fun logoutWaitsForInFlightDiskWriteAndSuppressesOldCompletionCallback() = runBlocking {
        val events = mutableListOf<String>()
        val disk = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            changes.begin().write {
                disk.await()
                events.add("saved")
            }
            events.add("stale callback")
        }
        val logout = launch(start = CoroutineStart.UNDISPATCHED) {
            changes.begin().write { events.add("logout") }
        }
        assertFalse(logout.isCompleted)
        disk.complete(Unit)
        first.join()
        logout.join()
        assertTrue(first.isCancelled)
        assertEquals(listOf("saved", "logout"), events)
    }

    @Test
    fun failedWriteReleasesLockAndOtherPlatformsRemainIndependent() = runBlocking {
        val other = PlatformAccountChanges().begin()
        val failed = runCatching { changes.begin().write { throw IOException("disk") } }
        assertTrue(failed.exceptionOrNull() is IOException)
        val events = mutableListOf<String>()
        changes.begin().write { events.add("retry") }
        other.write { events.add("other") }
        assertEquals(listOf("retry", "other"), events)
    }
}
