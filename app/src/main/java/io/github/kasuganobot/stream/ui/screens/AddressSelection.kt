package io.github.kasuganobot.stream.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Keep the selected HLS URL stable even if the next segment arrives during a long press. */
internal class AddressSelection<T : Any> {
    var sample by mutableStateOf<T?>(null)
        private set
    var pinned by mutableStateOf(false)
        private set

    fun begin(data: T) {
        if (!pinned) sample = data
    }

    fun finish(longPress: Boolean) {
        if (pinned) return
        if (longPress) pinned = sample != null else sample = null
    }

    fun resume() {
        pinned = false
        sample = null
    }
}
