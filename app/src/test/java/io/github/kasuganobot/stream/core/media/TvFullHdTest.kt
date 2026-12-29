package io.github.kasuganobot.stream.core.media

import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.platform.kick.KickHlsParser
import io.github.kasuganobot.stream.platform.twitch.TwitchHlsMasterParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvFullHdTest {
    private val fhd = StreamQuality("fhd", "原画", 8_000, width = 1920, height = 1080)
    private val hd = StreamQuality("hd", "高清", 2_000, width = 1280, height = 720)
    private val uhd = StreamQuality("4k", "原画", 3_000, width = 3840, height = 2160)
    private val audio = StreamQuality("audio_only", "1080p", 5_000)

    private fun choose(vararg options: StreamQuality) =
        rankedVideoQuality(options.toList(), TV_FULL_HD_RANK, isTv = true)

    @Test
    fun dimensionsTakePriorityOverRatesNamesAndPlatformKeysInBothOrientations() {
        val portrait = fhd.copy(id = "portrait", width = 1080, height = 1920)
        val tooWide = fhd.copy(width = 2560, bitrate = 4_000)
        val tooTall = portrait.copy(height = 1921)
        val mislabeled = uhd.copy(name = "1080P")
        val real = fhd.copy(id = "uhd", name = "原画4K")
        assertEquals(fhd, choose(uhd, audio, hd, fhd, tooWide))
        assertEquals(portrait, choose(tooTall, portrait, hd))
        assertEquals(real, choose(mislabeled, real, tooTall))
        assertEquals(hd, choose(uhd, tooWide, hd, audio))
        assertNull(choose(uhd, audio, tooWide, tooTall))
        assertNull(choose(audio))
        assertNull(choose())
        assertEquals(hd, rankedVideoQuality(listOf(uhd, fhd, hd), TV_FULL_HD_RANK, isTv = false))
    }

    @Test
    fun explicitLabelsOutrankEstimatesWithoutReadingOpaqueIdsAsResolution() {
        val source = StreamQuality("0", "原画1080P60", 10_000)
        val lower = StreamQuality("video", "超清720p", 2_500)
        val inferred = StreamQuality("uhd", "蓝光4M", 4_000)
        assertEquals(source, choose(inferred, lower, source))
        for (name in listOf("2K60", "4K", "UHD", "超高清 2.5K", "1440p60", "原画8k", "2560×1080")) {
            val oversize = StreamQuality("0", name, 4_500)
            assertTrue(name, oversize.aboveFullHd())
            assertEquals(lower, choose(oversize, lower))
        }
        for (name in listOf("1920x1080", "1080 × 1920", "Full HD", "FHD60", "原画1080p")) {
            val named = StreamQuality("source", name)
            assertEquals(name, named, choose(lower, named))
        }
        for (name in listOf("4000K", "4Mbps", "8kbps", "蓝光4M")) {
            assertFalse(name, inferred.copy(name = name).aboveFullHd())
        }
    }

    @Test
    fun unknownTiersUseBluRayOrTheOnlyPlausibleSource() {
        val original = StreamQuality("0", "原画")
        val bluRay = StreamQuality("uhd", "蓝光4M", 4_000)
        val low = StreamQuality("2000", "超清", 2_000)
        assertEquals(bluRay, choose(original, bluRay, low, audio))
        assertEquals(original, choose(original, low))
        assertEquals(low, choose(uhd, low))
        assertEquals(original, choose(original))
    }

    @Test
    fun twitchAndKickMasterPlaylistsPreferAvcAndNormalCadenceAtFullHd() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=2560x1440,FRAME-RATE=30,CODECS="avc1.4D4020"
            qhd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,FRAME-RATE=30,CODECS="hvc1.1.6.L123"
            hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=7500000,RESOLUTION=1920x1080,FRAME-RATE=60,CODECS="avc1.4D4020"
            fast.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,FRAME-RATE=29.97,CODECS="mp4a.40.2,avc3.4D401F"
            fullhd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720,FRAME-RATE=30,CODECS="avc1.4D4020"
            hd.m3u8
        """.trimIndent()
        val url = "https://example.test/video/master.m3u8"
        val twitch = TwitchHlsMasterParser.parse(master, url).qualities
        val kick = KickHlsParser.parseMasterPlaylist(master, url).map { it.quality }
        for (tiers in listOf(twitch, kick)) {
            assertEquals(6_500, preferredFullHdQuality(tiers)?.bitrate)
            assertEquals(7_500, preferredFullHdQuality(tiers.filter { it.bitrate != 6_500 })?.bitrate)
        }
    }
}
