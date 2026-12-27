package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Stop completion and the recorder state collector can report the same file concurrently. */
internal class RecordingIndexWriter(
    private val persist: suspend (RecordedVideoItem) -> Unit,
    private val onError: (Throwable) -> Unit
) {
    private val mutex = Mutex()
    private val saved = LinkedHashSet<String>()

    suspend fun save(item: RecordedVideoItem) {
        mutex.withLock {
            if (item.id in saved) return
            if (executeBridgeMutation(onError) { persist(item) }) {
                saved.add(item.id)
                if (saved.size > 128) saved.remove(saved.first())
            }
        }
    }
}
