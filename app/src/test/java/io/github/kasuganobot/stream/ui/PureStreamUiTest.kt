package io.github.kasuganobot.stream.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import io.github.kasuganobot.stream.ui.screens.formatAccountLoginSubtitle
import io.github.kasuganobot.stream.ui.theme.resolvePureStreamColorScheme
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PureStreamUiTest {

    @Test
    fun amoledThemeProducesPureBlackBackgroundAndSurface() {
        val amoled = resolvePureStreamColorScheme(
            context = null,
            themeMode = ThemeModePreference.AMOLED,
            dynamicColor = false,
            systemInDarkTheme = false
        )
        assertEquals(Color.Black, amoled.background)
        assertEquals(Color.Black, amoled.surface)
        assertEquals(Color.Black, amoled.surfaceDim)
        assertEquals(Color.Black, amoled.surfaceContainerLowest)
        assertTrue(amoled.onBackground.luminance() > 0.8f)

        val light = resolvePureStreamColorScheme(
            context = null,
            themeMode = ThemeModePreference.LIGHT,
            dynamicColor = false,
            systemInDarkTheme = true
        )
        assertTrue(light.background.luminance() > 0.85f)
    }

    @Test
    fun zxingQrCodeGeneratorEncodesValidPixelMatrix() {
        val url = "https://passport.bilibili.com/h5-app/passport/login/scan?qrcode_key=purestream_2026"
        val pixels = QrCodeGenerator.encodeQrArgbPixels(content = url, sizePx = 256)
        assertEquals(256 * 256, pixels.size)

        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val blackCount = pixels.count { it == black }
        val whiteCount = pixels.count { it == white }

        assertEquals(pixels.size, blackCount + whiteCount)
        assertTrue("QR matrix must contain dark modules", blackCount > 2_000)
        assertTrue("QR matrix must contain quiet zone & light modules", whiteCount > 2_000)

        // Verify base64 PNG data URI decoding for Huya official QR images
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
        val dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(fakePng)
        assertTrue(QrCodeGenerator.isBase64PngDataUri(dataUri))
        assertFalse(QrCodeGenerator.isBase64PngDataUri(url))
        val decoded = QrCodeGenerator.decodeBase64PngDataUri(dataUri)
        assertTrue(fakePng.contentEquals(decoded))
    }

    @Test
    fun webLoginCookieMergerAndTokenDetectionWorksAcrossAllPlatforms() {
        val mergedBili = PlatformWebLoginHelper.mergeCookieStrings(
            listOf(
                "buvid3=abc; SESSDATA=old_val",
                "SESSDATA=real_sess_123; DedeUserID=987654; bili_jct=csrf_tok"
            )
        )
        assertTrue(mergedBili.contains("SESSDATA=real_sess_123"))
        assertFalse(mergedBili.contains("old_val"))
        assertTrue(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.BILIBILI, mergedBili))
        assertFalse(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.BILIBILI, "buvid3=guest_only"))

        // Huya desktop login URL, Desktop Chrome UA, lgn.huya.com probe domain, and broadened (uid + proof) check
        assertEquals("https://www.huya.com/", PlatformWebLoginHelper.loginUrlFor(Platform.HUYA))
        assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, PlatformWebLoginHelper.userAgentFor(Platform.HUYA))
        assertEquals(NetworkClientFactory.MOBILE_ANDROID_UA, PlatformWebLoginHelper.userAgentFor(Platform.BILIBILI))
        assertEquals(NetworkClientFactory.MOBILE_ANDROID_UA, PlatformWebLoginHelper.userAgentFor(Platform.DOUYU))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.HUYA).contains("https://lgn.huya.com"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.HUYA).contains("https://udblgn.huya.com"))

        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "yyuid=102938; udb_biztoken=huya_tok"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "udb_uid=1199573670219; udb_cred=huya_cred_tok"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "udb_uid=1199573670219; udb_l=huya_l_tok"
            )
        )
        assertFalse(
            "Anonymous device cookie with only guid or unpaired yyuid must not count as logged in",
            PlatformWebLoginHelper.hasAuthenticatedToken(Platform.HUYA, "yyuid=102938; guid=device_only")
        )

        // All three platforms advertise App QR scan + Web login in ProfileSettingsScreen
        for (p in Platform.entries) {
            assertEquals(
                "未登录 · 支持 App 扫码 / 网页登录",
                formatAccountLoginSubtitle(platform = p, loggedIn = false, supportsQr = p != Platform.HUYA)
            )
            assertEquals(
                "已登录 · Cookie 凭证已就绪",
                formatAccountLoginSubtitle(platform = p, loggedIn = true)
            )
        }

        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_uid=5566; acf_auth=douyu_tok"
            )
        )
    }

    @Test
    fun decoderBadgeAndRecordingFormattersRenderExpectedLabels() {
        val hwState = LiveRoomUiState(
            decodeMode = DecodeMode.HARDWARE_DEFAULT,
            activeVideoDecoderName = "c2.qti.hevc.decoder",
            isSoftwareDecodingActive = false
        )
        assertEquals("硬解 · HEVC", hwState.decoderBadgeLabel)

        val swFallbackState = LiveRoomUiState(
            decodeMode = DecodeMode.HARDWARE_DEFAULT,
            activeVideoDecoderName = "c2.android.avc.decoder",
            isSoftwareDecodingActive = true
        )
        assertEquals("软解 · AVC", swFallbackState.decoderBadgeLabel)

        assertEquals("01:24", UiFormatters.formatDurationClock(84L))
        assertEquals("01:02:03", UiFormatters.formatDurationClock(3723L))
        assertEquals("18.4 MB", UiFormatters.formatByteSize(19_293_798L))

        // Black danmaku (#000000) becomes legible on dark/AMOLED chat backgrounds
        val adjustedOnDark = UiFormatters.readableDanmakuColor(0x000000, isDarkSurface = true)
        assertTrue(adjustedOnDark.luminance() > 0.5f)
    }

    @Test
    fun previewBridgeAndDirectJumpInputContractsBehaveCleanly() {
        val r1 = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            title = "LPL 官方直播",
            streamerName = "英雄联盟赛事",
            status = LiveStatus.LIVE
        )
        val r2 = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "9999",
            title = "相声专场",
            streamerName = "斗鱼主播",
            status = LiveStatus.OFFLINE
        )
        val bridge = PreviewStreamUiBridge(initialFollowed = listOf(r2, r1))

        bridge.togglePinRoom(Platform.DOUYU, "9999")
        assertTrue(bridge.followedRooms.value.first().isPinned)
        assertEquals("9999", bridge.followedRooms.value.first().roomId)

        bridge.updateDanmakuConfig { it.copy(areaFraction = 0.25f, opacity = 0.65f) }
        assertEquals(0.25f, bridge.preferences.value.danmakuConfig.areaFraction, 0.001f)
        assertEquals(0.65f, bridge.preferences.value.danmakuConfig.opacity, 0.001f)

        bridge.toggleRecording()
        assertTrue(bridge.liveRoomState.value.recordingState is RecordingState.Recording)

        val parsed = RoomInputParser.parseUrlOrPrefixed("虎牙 lpl")
        assertNotNull(parsed)
        assertEquals(Platform.HUYA, parsed?.platform)
        assertEquals("lpl", parsed?.roomId)
    }
}
