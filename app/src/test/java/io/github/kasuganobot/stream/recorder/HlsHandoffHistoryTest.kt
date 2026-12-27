package io.github.kasuganobot.stream.recorder

import io.github.kasuganobot.stream.recorder.HlsHandoffHistory.Writer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsHandoffHistoryTest {
    private val history = HlsHandoffHistory()
    private val shared = Writer.Player(1, 1)
    private val bridge = Writer.Standalone(1)
    private val resumed = Writer.Player(2, 2)

    private fun segment(source: Writer, data: String, init: String? = null, seq: Long? = null) =
        history.identify(source, init?.toByteArray(), listOf(data.toByteArray()), intArrayOf(data.length), seq)

    @Test
    fun matchingIsIndependentOfSlabLayoutButConfinedToTheOverlapAndCurrentInit() {
        history.committed(segment(shared, "abcd", "init"))
        val split = history.identify(
            bridge, "init".toByteArray(),
            listOf("abcUnused".toByteArray(), "dUnused".toByteArray()), intArrayOf(3, 1), null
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
    fun playlistIdentitySurvivesReattachmentButDoesNotConfuseUnrelatedSources() {
        val stream = "https://cdn.example.com/channel.m3u8?quality=hi"
        val player = "gen:16:$stream&token=old"
        assertTrue(LiveStreamRecorder.sameHandoffPlaylist(player, "gen:17:$stream&token=new"))
        assertTrue(LiveStreamRecorder.sameHandoffPlaylist(player, "standalone:2:$stream"))
        assertFalse(LiveStreamRecorder.sameHandoffPlaylist(player, "gen:18:${stream.replace("hi", "lo")}"))
        assertFalse(LiveStreamRecorder.sameHandoffPlaylist("gen:16", "gen:17"))
    }

    @Test
    fun handoverPreservesAnIdenticalNewNumberedSlateOnAnUnchangedTimeline() {
        history.committed(segment(shared, "A", seq = 100))
        history.committed(segment(shared, "B", seq = 101))
        assertFalse(history.consumeReplayedPrefix(segment(bridge, "A", seq = 102)))
        history.committed(segment(bridge, "A", seq = 102))
        assertFalse(history.consumeReplayedPrefix(segment(bridge, "C", seq = 103)))
    }

    @Test
    fun stopAgainBeforeAnyFreshPlayerBytesAndSwitchRenditionWithinOneGeneration() {
        history.committed(segment(shared, "A", seq = 100))
        history.committed(segment(bridge, "B", seq = 101))
        history.committed(segment(bridge, "C", seq = 102))
        history.newTimeline()
        assertTrue(history.consumeReplayedPrefix(segment(resumed, "B", seq = 1)))
        assertTrue(history.consumeReplayedPrefix(segment(resumed, "C", seq = 2)))
        history.newTimeline()
        val nextBridge = Writer.Standalone(2)
        assertTrue(history.consumeReplayedPrefix(segment(nextBridge, "B", seq = 101)))
        assertTrue(history.consumeReplayedPrefix(segment(nextBridge, "C", seq = 102)))
        assertFalse(history.consumeReplayedPrefix(segment(nextBridge, "D", seq = 103)))
        history.committed(segment(resumed, "D", seq = 3))
        history.newTimeline()
        assertTrue(history.consumeReplayedPrefix(segment(Writer.Player(2, 3), "D", seq = 42)))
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
