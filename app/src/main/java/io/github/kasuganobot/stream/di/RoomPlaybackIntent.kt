package io.github.kasuganobot.stream.di

/**
 * Main-thread playback intent for the current room. Room metadata and chat outlive a stop.
 * The controller only knows about streams it has already received, so a pending lookup
 * needs its own guard against a late start.
 */
internal class RoomPlaybackIntent {
    var requested = false
        private set
    private var resumePausedPlayer = false
    private var deferredLookup: (() -> Unit)? = null

    fun request() {
        requested = true
        discardSource()
    }

    fun stop() {
        requested = false
        discardSource()
    }

    // Room detail can correct the fast-start target without changing the user's choice.
    fun discardSource() {
        resumePausedPlayer = false
        deferredLookup = null
    }

    fun pauseForBackground(wantsPlayback: Boolean) {
        // A repeated onStop sees a paused player. Preserve the first pause until it is consumed.
        if (wantsPlayback) {
            requested = true
            resumePausedPlayer = true
        }
    }

    fun canStart(hostVisible: Boolean, backgroundPlay: Boolean, retry: () -> Unit): Boolean {
        if (!requested) return false
        if (hostVisible || backgroundPlay) {
            deferredLookup = null
            return true
        }
        // Keep only the latest selection. Signed stream URLs may expire before the next onStart.
        deferredLookup = retry
        return false
    }

    fun onForeground(resumePlayer: () -> Unit) {
        val lookup = deferredLookup
        deferredLookup = null
        if (resumePausedPlayer) {
            resumePausedPlayer = false
            resumePlayer()
        }
        if (requested) lookup?.invoke()
    }
}
