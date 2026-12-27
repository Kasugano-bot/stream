package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.recorder.HlsHandoffHistory.Writer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsHandoffHistoryTest {
    private val history = HlsHandoffHistory()
    private val shared = Writer.Player(1)
    private val bridge = Writer.Standalone
    private val resumed = Writer.Player(2)

    private fun segment(source: Writer, data: String, init: String? = null) =
        history.identify(source, init?.toByteArray(), listOf(data.toByteArray()), intArrayOf(data.length))

    @Test
    fun matchingIsIndependentOfSlabLayoutButConfinedToTheOverlapAndCurrentInit() {
        history.committed(segment(shared, "abcd", "init"))
        val split = history.identify(
            bridge, "init".toByteArray(),
            listOf("abcUnused".toByteArray(), "dUnused".toByteArray()), intArrayOf(3, 1)
        )
        assertTrue(history.consumeReplayedPrefix(split))
        assertFalse(history.consumeReplayedPrefix(split))
        history.committed(split)
        assertFalse(history.consumeReplayedPrefix(segment(bridge, "abcd", "init")))
        assertFalse(history.consumeReplayedPrefix(segment(resumed, "abcd", "changed init")))
        assertTrue(history.consumeReplayedPrefix(segment(resumed, "abcd", "init")))
        history.committed(segment(resumed, "next", "init"))
        assertFalse(history.consumeReplayedPrefix(segment(resumed, "abcd", "init")))
        history.committed(null)
        assertFalse(history.consumeReplayedPrefix(segment(bridge, "next", "init")))
    }

    @Test
    fun historyIsBoundedAndANewGenerationMayOverlapWithoutAStandaloneDownload() {
        repeat(15) { history.committed(segment(shared, "media-$it")) }
        assertTrue(history.consumeReplayedPrefix(segment(resumed, "media-13")))
        assertTrue(history.consumeReplayedPrefix(segment(resumed, "media-14")))
        assertFalse(history.consumeReplayedPrefix(segment(resumed, "media-13")))
        assertFalse(history.consumeReplayedPrefix(segment(bridge, "media-0")))
    }
}
