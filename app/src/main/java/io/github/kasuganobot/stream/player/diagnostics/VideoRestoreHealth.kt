package io.github.kasuganobot.stream.player.diagnostics

/** A foreground video restore is part of the existing playback, not another room startup. */
internal class VideoRestoreHealth {
    private var requestedAt: Long? = null
    private var attempts = 0
    private var frames = 0
    private var resumed = 0
    private var frameMs: Long? = null
    private var readyMs: Long? = null
    private var longestFrameMs: Long? = null
    private var bufferMs = 0L
    val pending get() = requestedAt != null

    fun request(now: Long) {
        requestedAt = now
        attempts++
        frameMs = null
        readyMs = null
    }

    fun frame(now: Long, state: WatchState) {
        val start = requestedAt ?: return
        if (frameMs != null || now < start) return
        if (now - start > PowerWindows.MAX_SAMPLE_GAP_MS || state.visibility == Visibility.BACKGROUND) {
            cancel()
            return
        }
        frames++
        frameMs = now - start
        longestFrameMs = maxOf(longestFrameMs ?: 0L, now - start)
        checkPlaying(now, state)
    }

    fun update(now: Long, dt: Long, previous: WatchState, next: WatchState, gap: Boolean) {
        val start = requestedAt ?: return
        if (gap || now - start > PowerWindows.MAX_SAMPLE_GAP_MS) {
            cancel()
            return
        }
        if (previous.phase == Phase.BUFFERING) bufferMs += minOf(dt, (now - start).coerceAtLeast(0L))
        if (next.visibility == Visibility.BACKGROUND || next.phase != Phase.PLAYING && next.phase != Phase.BUFFERING) {
            cancel()
            return
        }
        checkPlaying(now, next)
    }

    private fun checkPlaying(now: Long, state: WatchState) {
        val start = requestedAt ?: return
        if (frameMs != null && state.playing && state.video) {
            resumed++
            readyMs = (now - start).coerceAtLeast(0L)
            requestedAt = null
        }
    }

    fun cancel() { requestedAt = null }

    fun summary(): String = if (attempts == 0) "" else
        " videoRestores=$attempts restoreFrames=$frames restorePlaying=$resumed" +
            " restoreFrameMs=${frameMs.value()} restoreReadyMs=${readyMs.value()}" +
            " maxRestoreFrameMs=${longestFrameMs.value()} restoreBufferMs=$bufferMs"
}
