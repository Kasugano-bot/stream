package io.github.kasuganobot.stream.player.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRestoreHealthTest {
    private val active = WatchState(phase = Phase.PLAYING, mode = WatchMode.HW, audio = true, video = true)
    private val hidden = active.copy(mode = WatchMode.VIDEO_DISABLED, video = false, visibility = Visibility.BACKGROUND)

    @Test
    fun recordsReturningFrameAndActualPlayingSeparatelyFromStartupAndOtherBuffers() {
        val h = SessionHealth(0)
        h.update(1_000, active)
        h.frame(1_100)
        h.update(3_000, active.copy(phase = Phase.BUFFERING))
        h.update(3_300, active)
        h.update(10_000, hidden)
        h.update(11_500, hidden.copy(visibility = Visibility.APP))
        h.restore.request(11_514)
        h.update(11_566, active.copy(phase = Phase.BUFFERING))
        h.frame(13_757)
        h.frame(13_760)
        assertTrue("restoreFrameMs=2243 restoreReadyMs=-" in h.summary())
        h.update(14_346, active)
        assertTrue("firstFrameMs=1100" in h.summary())
        assertTrue("rebuffer=2 rebufferMs=3080" in h.summary())
        assertTrue("videoRestores=1 restoreFrames=1 restorePlaying=1" in h.checkpoint())
        assertTrue("restoreFrameMs=2243 restoreReadyMs=2832 maxRestoreFrameMs=2243 restoreBufferMs=2780" in h.summary())
        h.restore.request(20_000)
        h.frame(20_720)
        assertTrue("videoRestores=2 restoreFrames=2 restorePlaying=2" in h.summary())
        assertTrue("restoreFrameMs=720 restoreReadyMs=720 maxRestoreFrameMs=2243 restoreBufferMs=2780" in h.summary())
    }

    @Test
    fun pausingLeavingChangingSourceAndLongGapsDoNotBorrowAnUnrelatedFirstFrame() {
        val h = SessionHealth(0)
        h.update(0, active)
        assertFalse("videoRestores" in h.summary())
        for ((index, next) in listOf(hidden, active.copy(phase = Phase.PAUSED), active.copy(phase = Phase.PREPARING)).withIndex()) {
            val now = index * 100L
            h.update(now, active)
            h.restore.request(now + 1)
            h.update(now + 2, next)
            h.frame(now + 50)
        }
        h.update(300, active)
        h.restore.request(305)
        h.update(100_000, active)
        h.frame(100_001)
        assertTrue("videoRestores=4 restoreFrames=0 restorePlaying=0" in h.summary())
        assertTrue("restoreFrameMs=- restoreReadyMs=- maxRestoreFrameMs=- restoreBufferMs=0" in h.summary())
    }
}
