package io.github.kasuganobot.stream.di

/**
 * Main-thread playback intent for the current room. Room metadata and chat outlive a stop.
 * The controller only knows about streams it has already received, so a pending lookup
 * needs its own guard against a late start.
 */
internal class RoomPlaybackIntent {
    var requested = false
        private set
    // A room lookup and its first stream lookup share one bounded wait per explicit play.
    var openingRetryUsed = false
    private var resumePausedPlayer = false
    val willResumeOnForeground: Boolean get() = requested && resumePausedPlayer
    private var deferredLookup: (() -> Unit)? = null

    fun request() {
        requested = true
        openingRetryUsed = false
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

    fun pauseForBackground(wantsPlayback: Boolean, awaitingNetwork: Boolean = false) {
        // Preserve the first automatic pause, including a player waiting for connectivity.
        // An explicit stop always wins over a late network callback.
        if (wantsPlayback || (requested && awaitingNetwork)) {
            requested = true
            resumePausedPlayer = true
        }
    }

    fun mayPlayInBackground(backgroundPlay: Boolean, hasPlaybackService: Boolean): Boolean =
        backgroundPlay && hasPlaybackService

    fun canStart(
        hostVisible: Boolean,
        backgroundPlay: Boolean,
        hasPlaybackService: Boolean,
        retry: () -> Unit
    ): Boolean {
        if (!requested) return false
        // The first media service can only start while visible. A cold lookup completed
        // after Home must not start unowned background audio.
        if (hostVisible || mayPlayInBackground(backgroundPlay, hasPlaybackService)) {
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
