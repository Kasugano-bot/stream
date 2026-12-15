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
import io.github.kasuganobot.stream.ui.screens.ChatAutoScrollLogic
import io.github.kasuganobot.stream.ui.screens.DragActivationDecision
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import io.github.kasuganobot.stream.ui.screens.PlayerGestureGuard
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import io.github.kasuganobot.stream.ui.screens.formatAccountLoginSubtitle
import io.github.kasuganobot.stream.ui.theme.resolvePureStreamColorScheme
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun playerGestureGuardExcludesNotificationShadeHomeBarAndBackEdges() {
        // 1. Fullscreen (e.g. 2400x1080 @ 3.0x density, 42dp top status/cutout inset, 24dp bottom gesture bar, 32dp side back inset)
        val fsZones = PlayerGestureGuard.computeGuardZonesPx(
            isFullscreen = true,
            densityScale = 3.0f,
            systemTopInsetPx = 126f,
            systemBottomInsetPx = 72f,
            maxSideGestureInsetPx = 96f
        )
        assertEquals(162f, fsZones.topGuardPx, 0.01f)     // max(48*3=144, 126+36=162)
        assertEquals(144f, fsZones.bottomGuardPx, 0.01f)  // max(48*3=144, 72+36=108)
        assertEquals(96f, fsZones.sideGuardPx, 0.01f)     // max(28*3=84, 96)

        // Immersive fullscreen when system reports 0 insets still enforces 48dp top/bottom & 28dp side
        val fsZeroInsets = PlayerGestureGuard.computeGuardZonesPx(
            isFullscreen = true,
            densityScale = 3.0f,
            systemTopInsetPx = 0f,
            systemBottomInsetPx = 0f,
            maxSideGestureInsetPx = 0f
        )
        assertEquals(144f, fsZeroInsets.topGuardPx, 0.01f)
        assertEquals(144f, fsZeroInsets.bottomGuardPx, 0.01f)
        assertEquals(84f, fsZeroInsets.sideGuardPx, 0.01f)

        val fsW = 2400f
        val fsH = 1080f
        // Top notification shade pull-down rejected
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 600f, downY = 18f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 1800f, downY = 161.5f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        // Bottom swipe-up to Home / Recents rejected
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 1200f, downY = 1065f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 1800f, downY = fsH - fsZones.bottomGuardPx + 0.5f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        // Left & right system back-swipe edges rejected
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 40f, downY = 540f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = fsW - 40f, downY = 540f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        // Valid middle-left (brightness) and middle-right (volume) drags accepted
        assertTrue(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 480f, downY = 540f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )
        assertTrue(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 1920f, downY = 540f, viewportWidth = fsW, viewportHeight = fsH,
                topGuardPx = fsZones.topGuardPx, bottomGuardPx = fsZones.bottomGuardPx, sideGuardPx = fsZones.sideGuardPx
            )
        )

        // 2. Portrait embedded 16:9 viewport (1080x608 @ 3.0x density)
        val portraitZones = PlayerGestureGuard.computeGuardZonesPx(
            isFullscreen = false,
            densityScale = 3.0f,
            systemTopInsetPx = 110f,
            systemBottomInsetPx = 72f,
            maxSideGestureInsetPx = 60f
        )
        assertEquals(84f, portraitZones.topGuardPx, 0.01f)    // 28dp * 3
        assertEquals(72f, portraitZones.bottomGuardPx, 0.01f) // 24dp * 3
        assertEquals(72f, portraitZones.sideGuardPx, 0.01f)   // max(24dp * 3, 60)

        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 540f, downY = 40f, viewportWidth = 1080f, viewportHeight = 608f,
                topGuardPx = portraitZones.topGuardPx, bottomGuardPx = portraitZones.bottomGuardPx, sideGuardPx = portraitZones.sideGuardPx
            )
        )
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 540f, downY = 560f, viewportWidth = 1080f, viewportHeight = 608f,
                topGuardPx = portraitZones.topGuardPx, bottomGuardPx = portraitZones.bottomGuardPx, sideGuardPx = portraitZones.sideGuardPx
            )
        )
        assertTrue(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 260f, downY = 304f, viewportWidth = 1080f, viewportHeight = 608f,
                topGuardPx = portraitZones.topGuardPx, bottomGuardPx = portraitZones.bottomGuardPx, sideGuardPx = portraitZones.sideGuardPx
            )
        )
        assertTrue(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 820f, downY = 304f, viewportWidth = 1080f, viewportHeight = 608f,
                topGuardPx = portraitZones.topGuardPx, bottomGuardPx = portraitZones.bottomGuardPx, sideGuardPx = portraitZones.sideGuardPx
            )
        )

        // Degenerate / collapsed dimensions safely return false
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 10f, downY = 10f, viewportWidth = 0f, viewportHeight = 500f,
                topGuardPx = 20f, bottomGuardPx = 20f, sideGuardPx = 20f
            )
        )
        assertFalse(
            PlayerGestureGuard.isTouchInSafeGestureZone(
                downX = 50f, downY = 50f, viewportWidth = 200f, viewportHeight = 100f,
                topGuardPx = 60f, bottomGuardPx = 50f, sideGuardPx = 20f
            )
        )
    }

    @Test
    fun playerGestureActivationRequiresStrictVerticalTravelAndRollsBackOnCancel() {
        val slop = PlayerGestureGuard.computeActivationSlopPx(touchSlopPx = 24f, densityScale = 3.0f)
        // max(24 * 1.35 = 32.4, 14 * 3 = 42.0) -> 42.0px
        assertEquals(42f, slop, 0.01f)

        // Small jitter stays in WAIT
        assertEquals(
            DragActivationDecision.WAIT,
            PlayerGestureGuard.evaluateDragActivation(totalDx = 6f, totalDy = -18f, activationSlopPx = slop)
        )
        // Purposeful vertical upward/downward drag activates
        assertEquals(
            DragActivationDecision.ACTIVATE,
            PlayerGestureGuard.evaluateDragActivation(totalDx = 8f, totalDy = -48f, activationSlopPx = slop)
        )
        assertEquals(
            DragActivationDecision.ACTIVATE,
            PlayerGestureGuard.evaluateDragActivation(totalDx = -12f, totalDy = 50f, activationSlopPx = slop)
        )
        // Diagonal 45-degree swipe or horizontal swipe aborts for the rest of the gesture
        assertEquals(
            DragActivationDecision.ABORT,
            PlayerGestureGuard.evaluateDragActivation(totalDx = 38f, totalDy = 45f, activationSlopPx = slop)
        )
        assertEquals(
            DragActivationDecision.ABORT,
            PlayerGestureGuard.evaluateDragActivation(totalDx = -52f, totalDy = 10f, activationSlopPx = slop)
        )

        // System ACTION_CANCEL (synthesized as isConsumed = true) and multi-touch trigger rollback
        assertTrue(
            PlayerGestureGuard.shouldAbortAndRollbackActiveGesture(
                isPointerConsumedExternally = true,
                activePressedPointerCount = 1
            )
        )
        assertTrue(
            PlayerGestureGuard.shouldAbortAndRollbackActiveGesture(
                isPointerConsumedExternally = false,
                activePressedPointerCount = 2
            )
        )
        assertFalse(
            PlayerGestureGuard.shouldAbortAndRollbackActiveGesture(
                isPointerConsumedExternally = false,
                activePressedPointerCount = 1
            )
        )
    }

    @Test
    fun chatAutoScrollLogicPreservesPinDuringProgrammaticScrollAndShowsPillWhenScrolledUp() {
        assertTrue(ChatAutoScrollLogic.isNearBottom(lastVisibleIndex = 0, totalItemsCount = 0))
        assertTrue(ChatAutoScrollLogic.isNearBottom(lastVisibleIndex = 97, totalItemsCount = 100))
        assertFalse(ChatAutoScrollLogic.isNearBottom(lastVisibleIndex = 96, totalItemsCount = 100))

        // 1. Programmatic click-to-bottom NEVER unpins isPinnedToBottom even while far from bottom!
        assertTrue(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = true,
                isNearBottom = false,
                isUserDragging = false,
                hasActiveUserScrollGesture = false,
                isProgrammaticScrollToBottom = true
            )
        )

        // 2. Burst danmaku arrival (totalItemsCount grows before scrollToItem runs, no user touch) NEVER unpins!
        assertTrue(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = true,
                isNearBottom = false,
                isUserDragging = false,
                hasActiveUserScrollGesture = false,
                isProgrammaticScrollToBottom = false
            )
        )

        // 3. Genuine user upward drag or upward coasting fling past bottom threshold unpins cleanly
        assertFalse(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = true,
                isNearBottom = false,
                isUserDragging = true,
                hasActiveUserScrollGesture = true,
                isProgrammaticScrollToBottom = false
            )
        )
        assertFalse(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = true,
                isNearBottom = false,
                isUserDragging = false,
                hasActiveUserScrollGesture = true,
                isProgrammaticScrollToBottom = false
            )
        )

        // 4. Stays unpinned while user reads old messages far from bottom
        assertFalse(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = false,
                isNearBottom = false,
                isUserDragging = false,
                hasActiveUserScrollGesture = false,
                isProgrammaticScrollToBottom = false
            )
        )

        // 5. Floating "回到底部" pill is ALWAYS shown when unpinned even with unreadCount == 0!
        assertFalse(
            ChatAutoScrollLogic.shouldShowScrollToBottomPill(
                messageCount = 0,
                isPinnedToBottom = false,
                unreadCount = 0
            )
        )
        assertFalse(
            ChatAutoScrollLogic.shouldShowScrollToBottomPill(
                messageCount = 50,
                isPinnedToBottom = true,
                unreadCount = 0
            )
        )
        assertTrue(
            ChatAutoScrollLogic.shouldShowScrollToBottomPill(
                messageCount = 50,
                isPinnedToBottom = false,
                unreadCount = 0
            )
        )
        assertEquals("回到底部 · 自动滚动", ChatAutoScrollLogic.formatScrollToBottomPillLabel(0))
        assertEquals("12 条新弹幕 · 回到底部", ChatAutoScrollLogic.formatScrollToBottomPillLabel(12))

        // 6. Automatically re-pins when user scrolls back to bottom
        assertTrue(
            ChatAutoScrollLogic.computeNextPinState(
                currentlyPinned = false,
                isNearBottom = true,
                isUserDragging = false,
                hasActiveUserScrollGesture = false,
                isProgrammaticScrollToBottom = false
            )
        )

        // 7. Fast pre-jump index avoids lagging animation across 150+ items
        assertNull(ChatAutoScrollLogic.computePreJumpIndex(targetLastIndex = 40, currentLastVisibleIndex = 25))
        assertEquals(189, ChatAutoScrollLogic.computePreJumpIndex(targetLastIndex = 199, currentLastVisibleIndex = 30))
    }

    @Test
    fun streamTelemetryFormattersAndBridgeContractRenderBitrateAndNetworkSpeed() {
        assertEquals("0 kbps", UiFormatters.formatMediaBitrate(0L))
        assertEquals("0 kbps", UiFormatters.formatMediaBitrate(-500L))
        assertEquals("850 kbps", UiFormatters.formatMediaBitrate(850_000L))
        assertEquals("8.4 Mbps", UiFormatters.formatMediaBitrate(8_400_000L))
        assertEquals("18.6 Mbps", UiFormatters.formatMediaBitrate(18_600_000L))

        assertEquals("0 B/s", UiFormatters.formatNetworkSpeed(0L))
        assertEquals("512 B/s", UiFormatters.formatNetworkSpeed(512L))
        assertEquals("500 KB/s", UiFormatters.formatNetworkSpeed(512_000L))
        assertEquals("2.35 MB/s", UiFormatters.formatNetworkSpeed(2_464_154L))
        assertEquals("12.0 MB/s", UiFormatters.formatNetworkSpeed(12L * 1_048_576L))

        assertEquals(
            "码率 18.6 Mbps · 网速 2.35 MB/s",
            UiFormatters.formatStreamTelemetryLabel(
                mediaBitrateBps = 18_600_000L,
                networkBytesPerSec = 2_464_154L
            )
        )

        val bridge = PreviewStreamUiBridge()
        assertFalse(bridge.streamTelemetry.value.hasSample)
        bridge.streamTelemetry.value = LiveStreamTelemetryUi(
            mediaBitrateBps = 8_400_000L,
            networkBytesPerSec = 1_048_576L,
            renderedFps = 60f,
            hasSample = true
        )
        assertTrue(bridge.streamTelemetry.value.hasSample)
        assertEquals("码率 8.4 Mbps · 网速 1.00 MB/s", UiFormatters.formatStreamTelemetryLabel(
            bridge.streamTelemetry.value.mediaBitrateBps,
            bridge.streamTelemetry.value.networkBytesPerSec
        ))
        bridge.closeLiveRoom()
        assertFalse(bridge.streamTelemetry.value.hasSample)
    }
}
