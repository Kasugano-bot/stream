package io.github.kasuganobot.stream.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class AdaptiveDecodeCodecSelectorTest {

    private fun codecInfo(
        name: String,
        mimeType: String = "video/avc",
        hardwareAccelerated: Boolean,
        softwareOnly: Boolean,
        vendor: Boolean = hardwareAccelerated
    ): MediaCodecInfo = MediaCodecInfo.newInstance(
        /* name = */ name,
        /* mimeType = */ mimeType,
        /* codecMimeType = */ mimeType,
        /* capabilities = */ null,
        /* hardwareAccelerated = */ hardwareAccelerated,
        /* softwareOnly = */ softwareOnly,
        /* vendor = */ vendor,
        /* forceDisableAdaptive = */ false,
        /* forceSecure = */ false
    )

    @Test
    fun diagnosticsMatchTheInitializedCodecRatherThanTheRequestedPreference() {
        val hw = codecInfo("vendor.decoder", hardwareAccelerated = true, softwareOnly = false)
        val sw = codecInfo("vendor.other", hardwareAccelerated = false, softwareOnly = true)
        val selector = AdaptiveDecodeCodecSelector(DecodeMode.SOFTWARE_ONLY, MediaCodecSelector { mime, _, _ ->
            if (mime == "video/avc") listOf(hw, sw) else emptyList()
        })
        selector.getDecoderInfos("video/avc", false, false)
        selector.getDecoderInfos("audio/aac", false, false)
        assertEquals(true, selector.actualVideoHardware(hw.name))
        assertEquals(false, selector.actualVideoHardware(sw.name))
        assertEquals(false, selector.actualVideoHardware("c2.android.avc.decoder"))
        assertEquals(null, selector.actualVideoHardware("unreported.vendor.codec"))
    }

    @Test
    fun hardwareDefaultOrdersHardwareFirstAndKeepsSoftwareAsFallback() {
        val omxSw = codecInfo("OMX.google.h264.decoder", hardwareAccelerated = false, softwareOnly = true)
        val qtiHwPrimary = codecInfo("c2.qti.avc.decoder", hardwareAccelerated = true, softwareOnly = false)
        val c2Sw = codecInfo("c2.android.avc.decoder", hardwareAccelerated = false, softwareOnly = true)
        val qtiHwLowLatency = codecInfo("c2.qti.avc.decoder.low_latency", hardwareAccelerated = true, softwareOnly = false)

        val fakeBacking = MediaCodecSelector { _, _, _ ->
            listOf(omxSw, qtiHwPrimary, c2Sw, qtiHwLowLatency)
        }

        val selector = AdaptiveDecodeCodecSelector(
            mode = DecodeMode.HARDWARE_DEFAULT,
            backingSelector = fakeBacking
        )

        val ordered = selector.getDecoderInfos("video/avc", false, false)
        assertEquals(
            listOf(
                "c2.qti.avc.decoder",
                "c2.qti.avc.decoder.low_latency",
                "c2.android.avc.decoder",
                "OMX.google.h264.decoder"
            ),
            ordered.map { it.name }
        )
    }

    @Test
    fun softwareOnlySelectsSoftwareDecodersFirstAndPrefersCodec2Android() {
        val hwHevc = codecInfo(
            "c2.exynos.hevc.decoder",
            mimeType = "video/hevc",
            hardwareAccelerated = true,
            softwareOnly = false
        )
        val omxHevcSw = codecInfo(
            "OMX.google.hevc.decoder",
            mimeType = "video/hevc",
            hardwareAccelerated = false,
            softwareOnly = true
        )
        val c2HevcSw = codecInfo(
            "c2.android.hevc.decoder",
            mimeType = "video/hevc",
            hardwareAccelerated = false,
            softwareOnly = true
        )

        val selector = AdaptiveDecodeCodecSelector(
            mode = DecodeMode.SOFTWARE_ONLY,
            backingSelector = MediaCodecSelector { _, _, _ -> listOf(hwHevc, omxHevcSw, c2HevcSw) }
        )

        val result = selector.getDecoderInfos("video/hevc", false, false)
        assertEquals(
            listOf("c2.android.hevc.decoder", "OMX.google.hevc.decoder"),
            result.map { it.name }
        )
        assertTrue(result.all { it.softwareOnly })
    }

    @Test
    fun softwareOnlyFallsBackToAllDecodersWhenExoticMimeHasNoSoftwareCodec() {
        val exoticVendorHw = codecInfo(
            "c2.vendor.dolbyvision.decoder",
            mimeType = "video/dolby-vision",
            hardwareAccelerated = true,
            softwareOnly = false
        )
        val selector = AdaptiveDecodeCodecSelector(
            mode = DecodeMode.SOFTWARE_ONLY,
            backingSelector = MediaCodecSelector { _, _, _ -> listOf(exoticVendorHw) }
        )

        val result = selector.getDecoderInfos("video/dolby-vision", false, false)
        assertEquals(listOf("c2.vendor.dolbyvision.decoder"), result.map { it.name })
    }

    @Test
    fun dynamicModeSwitchAndDecoderNameClassificationWorkAtRuntime() {
        val hw = codecInfo("c2.mtk.avc.decoder", hardwareAccelerated = true, softwareOnly = false)
        val sw = codecInfo("c2.android.avc.decoder", hardwareAccelerated = false, softwareOnly = true)
        val selector = AdaptiveDecodeCodecSelector(
            mode = DecodeMode.HARDWARE_DEFAULT,
            backingSelector = MediaCodecSelector { _, _, _ -> listOf(sw, hw) }
        )

        assertEquals("c2.mtk.avc.decoder", selector.getDecoderInfos("video/avc", false, false).first().name)

        selector.mode = DecodeMode.SOFTWARE_ONLY
        assertEquals("c2.android.avc.decoder", selector.getDecoderInfos("video/avc", false, false).first().name)

        assertTrue(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.android.avc.decoder"))
        assertTrue(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.android.hevc.decoder"))
        assertTrue(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.android.av1-dav1d.decoder"))
        assertTrue(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.android.aac.decoder"))
        assertTrue(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("OMX.google.h264.decoder"))
        assertFalse(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.qti.avc.decoder"))
        assertFalse(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.goldfish.h264.decoder"))
        assertFalse(AdaptiveDecodeCodecSelector.isSoftwareDecoderName("c2.goldfish.hevc.decoder"))
    }

    @Test
    fun android17GoldfishAndSwcodecDecodersOrderDeterministicallyAcrossModes() {
        val swAvc = codecInfo("c2.android.avc.decoder", hardwareAccelerated = false, softwareOnly = true, vendor = false)
        val goldfishAvc = codecInfo("c2.goldfish.h264.decoder", hardwareAccelerated = true, softwareOnly = false, vendor = true)
        val selector = AdaptiveDecodeCodecSelector(
            mode = DecodeMode.HARDWARE_DEFAULT,
            backingSelector = MediaCodecSelector { _, _, _ -> listOf(swAvc, goldfishAvc) }
        )

        assertEquals(
            listOf("c2.goldfish.h264.decoder", "c2.android.avc.decoder"),
            selector.getDecoderInfos("video/avc", false, false).map { it.name }
        )

        selector.mode = DecodeMode.SOFTWARE_ONLY
        assertEquals(
            listOf("c2.android.avc.decoder"),
            selector.getDecoderInfos("video/avc", false, false).map { it.name }
        )
    }

    @Test
    fun computeVideoViewportDimensionsHandlesAllFiveAspectModes() {
        // 2400x1080 ultrawide phone screen displaying 1920x1080 (16:9) live stream
        val contain = computeVideoViewportDimensions(2400, 1080, 1920, 1080, VideoAspectMode.CONTAIN)
        assertEquals(1920 to 1080, contain)

        val cover = computeVideoViewportDimensions(2400, 1080, 1920, 1080, VideoAspectMode.COVER)
        assertEquals(2400 to 1350, cover)

        val fill = computeVideoViewportDimensions(2400, 1080, 1920, 1080, VideoAspectMode.FILL)
        assertEquals(2400 to 1080, fill)

        val ratio43 = computeVideoViewportDimensions(2400, 1080, 1920, 1080, VideoAspectMode.RATIO_4_3)
        assertEquals(1440 to 1080, ratio43)

        val ratio169 = computeVideoViewportDimensions(1080, 1920, 720, 1280, VideoAspectMode.RATIO_16_9)
        assertEquals(1080 to 608, ratio169)
    }
}
