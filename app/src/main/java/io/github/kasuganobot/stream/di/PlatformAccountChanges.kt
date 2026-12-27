package io.github.kasuganobot.stream.di

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One instance per platform. Network calls can overlap, only account writes are serialized. */
internal class PlatformAccountChanges {
    private val sequence = AtomicLong()
    private val writes = Mutex()

    val version: Long get() = sequence.get()

    fun begin(): Change = Change(sequence.incrementAndGet())

    /** A pending QR poll must not supersede an explicit save or logout that happened while waiting. */
    fun confirmQr(observedVersion: Long): Change {
        if (!sequence.compareAndSet(observedVersion, observedVersion + 1)) superseded()
        return Change(observedVersion + 1)
    }

    inner class Change(private val id: Long) {
        fun ensureCurrent() {
            if (id != version) superseded()
        }

        suspend fun write(block: suspend () -> Unit) {
            writes.withLock {
                ensureCurrent()
                block()
            }
            // A newer operation can arrive while DataStore is committing the previous write.
            ensureCurrent()
        }
    }

    private fun superseded(): Nothing = throw CancellationException("Account change superseded")
}
