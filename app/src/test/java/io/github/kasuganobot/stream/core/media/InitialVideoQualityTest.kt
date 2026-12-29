package io.github.kasuganobot.stream.core.media

import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.platform.kick.KickHlsParser
import io.github.kasuganobot.stream.platform.twitch.TwitchHlsMasterParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InitialVideoQualityTest {
    private val hd = StreamQuality(
        "hd", "HD", 2_500, width = 1280, height = 720, frameRate = 60.0, codecs = "avc1.4D4020"
    )

    @Test
    fun twitchAndKickExposeVariantHintsWithoutChangingPlatformOrderOrExplicitSelection() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,FRAME-RATE=60,CODECS="hvc1.1.6.L123"
            source.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2900000,RESOLUTION=1280x720,FRAME-RATE=30,CODECS="av01.0.08M.08"
            av1.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2700000,RESOLUTION=1280x720,FRAME-RATE=59.94,CODECS="avc1.4D4020"
            fast.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2200000,RESOLUTION=1280x720,FRAME-RATE=29.97,CODECS="mp4a.40.2,avc3.4D401F"
            balanced.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,FRAME-RATE=30,CODECS="hev1.1.6.L93"
            hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480,FRAME-RATE=25,CODECS="avc1.4D401F"
            smooth.m3u8
        """.trimIndent()
        val base = "https://example.test/master.m3u8"
        val twitch = TwitchHlsMasterParser.parse(master, base)
        val kick = KickHlsParser.parseMasterPlaylist(master, base)
        for (qualities in listOf(twitch.qualities, kick.map { it.quality })) {
            assertEquals(3_000, qualities.first().bitrate)
            val balanced = requireNotNull(rankedVideoQuality(qualities, 2, isTv = true))
            assertEquals(2_200, balanced.bitrate)
            assertEquals(1280 to 720, balanced.width to balanced.height)
            assertEquals(29.97, balanced.frameRate, 0.0)
            assertEquals("mp4a.40.2,avc3.4D401F", balanced.codecs)
            assertEquals(900, rankedVideoQuality(qualities, 3, isTv = true)?.bitrate)
            assertEquals(qualities.first(), rankedVideoQuality(qualities, 1, isTv = true))
            assertEquals(qualities[2], rankedVideoQuality(qualities, 2, isTv = false))
        }
        val av1 = twitch.qualities.single { it.bitrate == 2_900 }
        assertEquals("https://example.test/av1.m3u8", twitch.selectVariant(av1.id)?.url)
    }

    @Test
    fun portraitUsesTheSameLimitsAndLandscapeWinsAtTheSameTier() {
        val portrait = hd.copy(id = "portrait", width = 720, height = 1280, bitrate = 2_800)
        val smooth = portrait.copy(id = "smooth", width = 480, height = 854, bitrate = 900)
        val variants = listOf(
            portrait.copy(id = "tall", height = 1920, bitrate = 3_000),
            portrait,
            portrait.copy(id = "tallSd", width = 480, height = 1280, bitrate = 1_000),
            smooth
        )
        assertEquals(portrait, rankedVideoQuality(variants, 2, isTv = true))
        assertEquals(smooth, rankedVideoQuality(variants, 3, isTv = true))
        assertEquals(hd, rankedVideoQuality(variants + hd, 2, isTv = true))
    }

    @Test
    fun bitrateBudgetComesFirstAndLowerFpsAloneCannotForceTinyVideo() {
        val tiny = hd.copy(id = "tiny", width = 284, height = 160, bitrate = 200, frameRate = 30.0)
        val above = hd.copy(id = "above", bitrate = 3_001, frameRate = 30.0)
        val fast = hd.copy(id = "fast", bitrate = 2_900, frameRate = 120.0)
        assertEquals(hd, rankedVideoQuality(listOf(above, fast, hd, tiny), 2, isTv = true))
        assertEquals(tiny, rankedVideoQuality(listOf(above, hd, tiny), 3, isTv = true))
        assertEquals(hd, rankedVideoQuality(listOf(above, hd), 3, isTv = true))
    }

    @Test
    fun allOversizeVariantsPreferTheSmallestKnownFrameOrFallBackToBitrateForIncompleteSizes() {
        val uhd = hd.copy(id = "uhd", width = 3840, height = 2160, bitrate = 2_900)
        val fullHd = hd.copy(id = "fullHd", width = 1920, height = 1080)
        assertEquals(fullHd, rankedVideoQuality(listOf(uhd, fullHd), 2, isTv = true))
        val unknown = StreamQuality("other", "Other", 3_000)
        assertEquals(unknown, rankedVideoQuality(listOf(uhd, fullHd, unknown), 2, isTv = true))
    }

    @Test
    fun missingHintsRetainBitrateAndOrdinalFallbacksAndAudioIsExcluded() {
        val source = StreamQuality("source", "Source")
        val unknown = StreamQuality("other", "480p30 AVC", 2_700)
        val partial = StreamQuality("partial", "Partial", 800, width = 640)
        val audio = hd.copy(id = "audio_only", bitrate = 3_000)
        val variants = listOf(source, audio, unknown, partial)
        assertEquals(unknown, rankedVideoQuality(variants, 2, isTv = true))
        assertEquals(partial, rankedVideoQuality(variants, 3, isTv = true))
        assertNull(rankedVideoQuality(listOf(audio), 2, isTv = true))
        val unmeasured = listOf(source, unknown, hd, partial).map { it.copy(bitrate = 0) }
        assertEquals(unmeasured[2], rankedVideoQuality(unmeasured, 2, isTv = true))
        assertEquals(unmeasured.last(), rankedVideoQuality(unmeasured, 3, isTv = true))
    }
}
