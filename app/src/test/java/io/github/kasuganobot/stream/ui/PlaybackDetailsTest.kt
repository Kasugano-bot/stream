package io.github.kasuganobot.stream.ui

import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.PlaybackEndpoint
import io.github.kasuganobot.stream.player.diagnostics.SpeedWindow
import io.github.kasuganobot.stream.player.diagnostics.codecLabel
import io.github.kasuganobot.stream.ui.screens.AddressSelection
import io.github.kasuganobot.stream.ui.screens.cdnAttribution
import io.github.kasuganobot.stream.ui.screens.peerLabel
import io.github.kasuganobot.stream.ui.screens.visibleStreamUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PlaybackDetailsTest {
    @Test
    fun speedMeasuresActualIntervalAndResetsAcrossSourcesAndCounterResets() {
        val window = SpeedWindow()
        assertTrue(window.record(1, 0, 1_000).isEmpty())
        assertEquals(listOf(1200L), window.record(1, 1250, 2_500))
        assertEquals(listOf(1200L, 0L), window.record(1, 2250, 2_500))
        assertTrue(window.record(2, 3250, 20_000).isEmpty())
        assertTrue(window.record(2, 4250, 0).isEmpty())
        repeat(40) { window.record(2, 5000L + it * 1000, it * 10L) }
        assertEquals(24, window.record(2, 45_000, 400).size)
    }

    @Test
    fun codecIsTakenFromTheSelectedMediaFormat() {
        assertEquals("H.264 / AVC", codecLabel("video/avc", "hvc1.2.4.L150"))
        assertEquals("H.265 / HEVC", codecLabel(null, "hvc1.2.4.L150"))
        assertEquals("AV1", codecLabel("video/av01", null))
        assertEquals("AAC", codecLabel("audio/mp4a-latm", "mp4a.40.2"))
        assertEquals("", codecLabel(null, null))
    }

    @Test
    fun deliveryHintsUseDomainsAndPlatformLinesRatherThanUnrelatedText() {
        assertEquals("AWS IVS · 域名", cdnAttribution("https://us.live-video.net/a", Platform.KICK, "tx", ""))
        assertEquals("未知", cdnAttribution("https://notlive-video.net/a?x=alicdn.com", Platform.KICK, "tx", ""))
        assertEquals(
            "字节跳动 · 域名",
            cdnAttribution("https://edge.bytefcdnrd.com/live.flv", Platform.HUYA, "TX", "电信")
        )
        assertEquals("腾讯云 · 域名", cdnAttribution("https://edge.v.smtcdns.net/a", Platform.BILIBILI, "", "电信"))
        assertEquals("腾讯云 · 线路标识", cdnAttribution("https://video.huya.com/a", Platform.HUYA, "TX2", "电信"))
        assertEquals("Akamai · IP 推测", cdnAttribution("https://cdn.example.org", Platform.BILIBILI, "hw", "Akamai"))
    }

    @Test
    fun scrollingReleasesAnAddressButLongPressPreservesItUntilResume() {
        val address = AddressSelection<String>()
        address.begin("segment-1")
        address.finish(false)
        assertFalse(address.pinned)
        assertEquals(null, address.sample)
        address.begin("segment-2")
        address.finish(true)
        address.begin("segment-3")
        address.finish(false)
        assertTrue(address.pinned)
        assertEquals("segment-2", address.sample)
        address.resume()
        assertFalse(address.pinned)
        assertEquals(null, address.sample)
    }

    @Test
    fun defaultAddressHidesTokensAndExpansionNeverRevealsUserInfo() {
        val raw = "https://user:pass@example.org:8443/private/file.flv?token=sample#abc"
        assertEquals("https://example.org:8443/…", visibleStreamUrl(raw, false))
        assertEquals("https://example.org:8443/private/file.flv?token=sample", visibleStreamUrl(raw, true))
        assertFalse(visibleStreamUrl("garbage?token=sample", true).contains("token"))
        assertTrue(peerLabel(PlaybackEndpoint(raw, InetAddress.getByName("2001:db8::1"), 443)).endsWith("]:443"))
    }
}
