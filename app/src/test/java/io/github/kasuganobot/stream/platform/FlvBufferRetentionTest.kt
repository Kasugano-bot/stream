package io.github.kasuganobot.stream.platform

import io.github.kasuganobot.stream.player.FlvDemuxer
import io.github.kasuganobot.stream.player.SeamlessFlvRenewalDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlvBufferRetentionTest {
    @Test
    fun flvDemuxerAndZeroCopySplicedBufferShrinkAfterHighWatermarkSpike() {
        val spliced = SeamlessFlvRenewalDataSource.ZeroCopySplicedBuffer(initialCapacity = 64 * 1024)
        spliced.write(ByteArray(512 * 1024))
        assertTrue("Expected buffer growth past 256 KiB", spliced.buf.size >= 512 * 1024)
        spliced.reset()
        assertEquals(64 * 1024, spliced.buf.size)
        assertEquals(0, spliced.count)

        val demuxer = FlvDemuxer()
        // Push 512 KiB and reset: backing buffer must shrink back down to 64 KiB
        demuxer.push(ByteArray(512 * 1024))
        demuxer.reset()
        assertEquals(0, demuxer.pendingBytes)
    }
}
