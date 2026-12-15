package io.github.kasuganobot.stream.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouCookieHelper
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.screens.ChatAutoScrollLogic
import io.github.kasuganobot.stream.ui.screens.DragActivationDecision
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import io.github.kasuganobot.stream.ui.screens.PlayerGestureGuard
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import io.github.kasuganobot.stream.ui.screens.formatAccountLoginSubtitle
import io.github.kasuganobot.stream.ui.screens.formatDirectJumpTargetTitle
import io.github.kasuganobot.stream.ui.screens.matchesRouteRoomId
import io.github.kasuganobot.stream.ui.theme.brandColor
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
                "SESSDATA=real_sess_123; DedeUserID=987654; bili_jct=csrf_tok",
                "SESSDATA=deleted"
            )
        )
        assertTrue(mergedBili.contains("SESSDATA=real_sess_123"))
        assertFalse(mergedBili.contains("old_val"))
        assertFalse(mergedBili.contains("deleted"))
        assertTrue(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.BILIBILI, mergedBili))
        assertFalse(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.BILIBILI, "buvid3=guest_only"))
        assertFalse(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.BILIBILI, "SESSDATA=deleted; DedeUserID=987654"))

        // Login URLs, User-Agents, and cookie probe domains across all 5 platforms
        assertEquals("https://passport.bilibili.com/h5-app/passport/login", PlatformWebLoginHelper.loginUrlFor(Platform.BILIBILI))
        assertEquals("https://www.huya.com/", PlatformWebLoginHelper.loginUrlFor(Platform.HUYA))
        assertEquals("https://passport.douyu.com/index/login", PlatformWebLoginHelper.loginUrlFor(Platform.DOUYU))
        assertEquals(
            "https://www.douyin.com/login_page?service=https%3A%2F%2Flive.douyin.com%2F",
            PlatformWebLoginHelper.loginUrlFor(Platform.DOUYIN)
        )
        assertTrue(PlatformWebLoginHelper.loginUrlFor(Platform.KUAISHOU).startsWith("https://passport.kuaishou.com/pc/account/login/"))

        assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, PlatformWebLoginHelper.userAgentFor(Platform.HUYA))
        assertEquals(NetworkClientFactory.MOBILE_ANDROID_UA, PlatformWebLoginHelper.userAgentFor(Platform.DOUYIN))
        assertEquals(KuaishouCookieHelper.KUAISHOU_DESKTOP_UA, PlatformWebLoginHelper.userAgentFor(Platform.KUAISHOU))
        assertEquals(NetworkClientFactory.MOBILE_ANDROID_UA, PlatformWebLoginHelper.userAgentFor(Platform.BILIBILI))
        assertEquals(NetworkClientFactory.MOBILE_ANDROID_UA, PlatformWebLoginHelper.userAgentFor(Platform.DOUYU))

        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.BILIBILI).contains("https://live.bilibili.com"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.HUYA).contains("https://lgn.huya.com"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.HUYA).contains("https://udblgn.huya.com"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.DOUYU).contains("https://passport.douyu.com"))
        assertEquals(
            listOf(
                "https://douyin.com",
                "https://www.douyin.com",
                "https://live.douyin.com",
                "https://login.douyin.com",
                "https://sso.douyin.com",
                "https://passport.douyin.com"
            ),
            PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.DOUYIN)
        )
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.KUAISHOU).contains("https://live.kuaishou.com"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.KUAISHOU).contains("https://passport.kuaishou.com"))

        // Natural App client names for QR scan instructions
        assertEquals("哔哩哔哩", PlatformWebLoginHelper.appClientNameFor(Platform.BILIBILI))
        assertEquals("虎牙直播", PlatformWebLoginHelper.appClientNameFor(Platform.HUYA))
        assertEquals("斗鱼直播", PlatformWebLoginHelper.appClientNameFor(Platform.DOUYU))
        assertEquals("抖音", PlatformWebLoginHelper.appClientNameFor(Platform.DOUYIN))
        assertEquals("快手", PlatformWebLoginHelper.appClientNameFor(Platform.KUAISHOU))

        // WebView navigation scheme blocker blocks custom App-jump schemes
        assertFalse(PlatformWebLoginHelper.shouldBlockNavigationScheme("https"))
        assertFalse(PlatformWebLoginHelper.shouldBlockNavigationScheme("HTTP"))
        assertTrue(PlatformWebLoginHelper.shouldBlockNavigationScheme("snssdk1128"))
        assertTrue(PlatformWebLoginHelper.shouldBlockNavigationScheme("aweme"))
        assertTrue(PlatformWebLoginHelper.shouldBlockNavigationScheme("kwai"))
        assertTrue(PlatformWebLoginHelper.shouldBlockNavigationScheme("ksnebula"))
        assertTrue(PlatformWebLoginHelper.shouldBlockNavigationScheme(null))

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

        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_uid=5566; acf_auth=douyu_tok"
            )
        )
        assertFalse(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_auth=deleted; acf_uid="
            )
        )

        // Douyin authenticated tokens (sessionid / sessionid_ss / sid_tt / uid_tt + sid_guard)
        assertTrue(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.DOUYIN, "ttwid=guest; sessionid=dy_sess_99"))
        assertTrue(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.DOUYIN, "sessionid_ss=dy_sess_ss_88"))
        assertTrue(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.DOUYIN, "sid_tt=dy_sid_77"))
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYIN,
                "uid_tt=554433; sid_guard=guard_tok%7C1750000000"
            )
        )
        assertFalse(
            "Unpaired uid_tt or deleted/empty Douyin cookies must not count as logged in",
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYIN,
                "ttwid=1%7Cguest; sessionid=deleted; sessionid_ss=; sid_tt=\"deleted\"; uid_tt=554433"
            )
        )

        // Kuaishou authenticated tokens (kuaishou.live.web_st / passToken)
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.KUAISHOU,
                "did=web_1234; kuaishou.live.web_st=ks_web_st_token"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.KUAISHOU,
                "did=web_1234; passToken=ks_pass_token"
            )
        )
        assertFalse(
            "Guest did or deleted/empty Kuaishou tokens must not count as logged in",
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.KUAISHOU,
                "did=web_1234; kuaishou.live.web_st=deleted; passToken="
            )
        )

        // All 5 platforms support QR + WebView + Cookie login modes
        val previewBridge = PreviewStreamUiBridge()
        for (p in Platform.entries) {
            assertTrue("Expected supportsQrLogin(true) for $p", previewBridge.supportsQrLogin(p))
            assertEquals(
                "未登录 · 支持扫码 / 网页 / Cookie 登录",
                formatAccountLoginSubtitle(platform = p, loggedIn = false, supportsQr = previewBridge.supportsQrLogin(p))
            )
            assertEquals(
                "未登录 · 支持网页 / Cookie 登录",
                formatAccountLoginSubtitle(platform = p, loggedIn = false, supportsQr = false)
            )
            assertEquals(
                "已登录 · Cookie 凭证已就绪",
                formatAccountLoginSubtitle(platform = p, loggedIn = true)
            )
        }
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

    @Test
    fun fivePlatformMetadataBrandColorsShareUrlsAndReferersAreComplete() {
        assertEquals(
            listOf(
                Platform.BILIBILI,
                Platform.HUYA,
                Platform.DOUYU,
                Platform.DOUYIN,
                Platform.KUAISHOU
            ),
            Platform.entries
        )

        assertEquals(Platform.BILIBILI, Platform.fromId("bilibili"))
        assertEquals(Platform.HUYA, Platform.fromId("HUYA"))
        assertEquals(Platform.DOUYU, Platform.fromId("douyu"))
        assertEquals(Platform.DOUYIN, Platform.fromId("Douyin"))
        assertEquals(Platform.KUAISHOU, Platform.fromId("KUAISHOU"))
        assertNull(Platform.fromId("unknown"))

        assertEquals(Color(0xFFFB7299), Platform.BILIBILI.brandColor())
        assertEquals(Color(0xFFFF9500), Platform.HUYA.brandColor())
        assertEquals(Color(0xFFFF5D23), Platform.DOUYU.brandColor())
        assertEquals(Color(0xFFFE2C55), Platform.DOUYIN.brandColor())
        assertEquals(Color(0xFFFF4906), Platform.KUAISHOU.brandColor())

        assertEquals("https://live.bilibili.com/6", UiFormatters.platformRoomShareUrl(Platform.BILIBILI, "6"))
        assertEquals("https://www.huya.com/lpl", UiFormatters.platformRoomShareUrl(Platform.HUYA, "lpl"))
        assertEquals("https://www.douyu.com/9999", UiFormatters.platformRoomShareUrl(Platform.DOUYU, "9999"))
        assertEquals(
            "https://live.douyin.com/954422906607",
            UiFormatters.platformRoomShareUrl(Platform.DOUYIN, "954422906607")
        )
        assertEquals(
            "https://live.kuaishou.com/u/3xabtjri8u2svtg",
            UiFormatters.platformRoomShareUrl(Platform.KUAISHOU, "3xabtjri8u2svtg")
        )

        assertEquals("https://live.bilibili.com/", UiFormatters.platformReferer(Platform.BILIBILI))
        assertEquals("https://www.huya.com/", UiFormatters.platformReferer(Platform.HUYA))
        assertEquals("https://www.douyu.com/", UiFormatters.platformReferer(Platform.DOUYU))
        assertEquals("https://live.douyin.com/", UiFormatters.platformReferer(Platform.DOUYIN))
        assertEquals("https://live.kuaishou.com/", UiFormatters.platformReferer(Platform.KUAISHOU))
        assertEquals("https://live.bilibili.com/", UiFormatters.platformReferer(null))
    }

    @Test
    fun roomInputParserAndDirectJumpFormatterHandleAllFivePlatformUrlsShareTextsAndPrefixes() {
        // Douyin URLs, share paragraphs, reflow links, and prefixes
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "954422906607"),
            RoomInputParser.parseUrlOrPrefixed("https://live.douyin.com/954422906607")
        )
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "954422906607"),
            RoomInputParser.parseUrlOrPrefixed("https://www.douyin.com/live/954422906607")
        )
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "954422906607"),
            RoomInputParser.parseUrlOrPrefixed("https://www.douyin.com/+954422906607")
        )
        val douyinShare = RoomInputParser.parseUrlOrPrefixed(
            "4.82 复制打开抖音，看看【测试主播】的直播 https://v.douyin.com/iYAbCd_9/ 08/15"
        )
        assertEquals(DirectRoomTarget(Platform.DOUYIN, "v.douyin.com:iYAbCd_9"), douyinShare)
        assertEquals("直达分享直播间 (iYAbCd_9)", formatDirectJumpTargetTitle(douyinShare!!))

        val douyinReflow = RoomInputParser.parseUrlOrPrefixed(
            "https://webcast.amemv.com/douyin/webcast/reflow/7719369248673729280?sec_user_id=MS4wLjAB"
        )
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "reflow:7719369248673729280:MS4wLjAB"),
            douyinReflow
        )
        assertEquals("直达分享直播间 (7719369248673729280)", formatDirectJumpTargetTitle(douyinReflow!!))

        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "7719369248673729280"),
            RoomInputParser.parseUrlOrPrefixed("https://www.iesdouyin.com/share/live/7719369248673729280")
        )
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "954422906607"),
            RoomInputParser.parseUrlOrPrefixed("抖音 954422906607")
        )
        assertEquals(
            DirectRoomTarget(Platform.DOUYIN, "954422906607"),
            RoomInputParser.parseUrlOrPrefixed("douyin:954422906607")
        )

        // Kuaishou URLs, mobile gifshow links, share paragraphs, /f/ tokens, and prefixes
        assertEquals(
            DirectRoomTarget(Platform.KUAISHOU, "3xabtjri8u2svtg"),
            RoomInputParser.parseUrlOrPrefixed("https://live.kuaishou.com/u/3xabtjri8u2svtg")
        )
        assertEquals(
            DirectRoomTarget(Platform.KUAISHOU, "KPL704668133"),
            RoomInputParser.parseUrlOrPrefixed("https://m.gifshow.com/fw/live/KPL704668133?cc=share_copylink")
        )
        assertEquals(
            DirectRoomTarget(Platform.KUAISHOU, "jiutianhu"),
            RoomInputParser.parseUrlOrPrefixed("https://live.kuaishou.com/profile/jiutianhu")
        )
        val ksShare = RoomInputParser.parseUrlOrPrefixed("来快手看直播 https://v.kuaishou.com/2y3z4A")
        assertEquals(DirectRoomTarget(Platform.KUAISHOU, "v.kuaishou.com:2y3z4A"), ksShare)
        assertEquals("直达分享直播间 (2y3z4A)", formatDirectJumpTargetTitle(ksShare!!))

        val ksFToken = RoomInputParser.parseUrlOrPrefixed("https://www.kuaishou.com/f/X-123_abc")
        assertEquals(DirectRoomTarget(Platform.KUAISHOU, "ks_f:X-123_abc"), ksFToken)
        assertEquals("直达分享直播间 (X-123_abc)", formatDirectJumpTargetTitle(ksFToken!!))

        assertEquals(
            DirectRoomTarget(Platform.KUAISHOU, "3xabtjri8u2svtg"),
            RoomInputParser.parseUrlOrPrefixed("快手 3xabtjri8u2svtg")
        )
        assertEquals(
            DirectRoomTarget(Platform.KUAISHOU, "jiutianhu"),
            RoomInputParser.parseUrlOrPrefixed("ks:jiutianhu")
        )
        assertEquals(
            "直达直播间 #954422906607",
            formatDirectJumpTargetTitle(DirectRoomTarget(Platform.DOUYIN, "954422906607"))
        )
    }

    @Test
    fun liveRoomMatchesRouteRoomIdGuardsShortLinkRotationAndCaseInsensitivePrincipalIds() {
        val douyinShortLinkResolved = LiveRoom(
            platform = Platform.DOUYIN,
            roomId = "954422906607",
            realRoomId = "7391827364512345678",
            title = "抖音测试直播间",
            streamerName = "抖音主播",
            extraData = mapOf("requestedRoomId" to "v.douyin.com:iYAbCd_9")
        )
        assertTrue(douyinShortLinkResolved.matchesRouteRoomId(Platform.DOUYIN, "v.douyin.com:iYAbCd_9"))
        assertTrue(douyinShortLinkResolved.matchesRouteRoomId(Platform.DOUYIN, "v.douyin.com:iyabcd_9"))
        assertTrue(douyinShortLinkResolved.matchesRouteRoomId(Platform.DOUYIN, "954422906607"))
        assertTrue(douyinShortLinkResolved.matchesRouteRoomId(Platform.DOUYIN, "7391827364512345678"))
        assertFalse(douyinShortLinkResolved.matchesRouteRoomId(Platform.KUAISHOU, "v.douyin.com:iYAbCd_9"))
        assertFalse(douyinShortLinkResolved.matchesRouteRoomId(Platform.DOUYIN, "v.douyin.com:otherLink"))

        val kuaishouRoom = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = "KPL704668133",
            realRoomId = "ks_stream_9988",
            title = "KPL 快手官方直播",
            streamerName = "KPL王者荣耀职业联赛",
            extraData = mapOf("requestedRoomId" to "v.kuaishou.com:2y3z4A")
        )
        assertTrue(kuaishouRoom.matchesRouteRoomId(Platform.KUAISHOU, "kpl704668133"))
        assertTrue(kuaishouRoom.matchesRouteRoomId(Platform.KUAISHOU, "KPL704668133"))
        assertTrue(kuaishouRoom.matchesRouteRoomId(Platform.KUAISHOU, "v.kuaishou.com:2y3z4A"))
        assertFalse(kuaishouRoom.matchesRouteRoomId(Platform.KUAISHOU, "  "))
    }

    @Test
    fun shouldDefaultToWebLoginSelectsMobileDirectLoginOnlyForDouyinOnPhones() {
        for (phoneWidthDp in listOf(360, 411, 599)) {
            assertTrue(
                "Douyin on phone ($phoneWidthDp dp) should default to built-in mobile WebView login",
                PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.DOUYIN, phoneWidthDp)
            )
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.BILIBILI, phoneWidthDp))
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.HUYA, phoneWidthDp))
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.DOUYU, phoneWidthDp))
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.KUAISHOU, phoneWidthDp))
        }

        for (tabletWidthDp in listOf(600, 840)) {
            for (platform in Platform.entries) {
                assertFalse(
                    "Large screen ($tabletWidthDp dp) for $platform should keep QR scan as default",
                    PlatformWebLoginHelper.shouldDefaultToWebLogin(platform, tabletWidthDp)
                )
            }
        }
    }

    @Test
    fun extractAuthFingerprintAndAutoCompleteWebLoginHandleFreshUnchangedAndSwitchedSessions() {
        // Unauthenticated / guest / deleted cookies produce empty fingerprint across all platforms
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.DOUYIN, ""))
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.DOUYIN, "ttwid=1%7Cguest; sessionid=deleted"))
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.BILIBILI, "buvid3=guest; SESSDATA=deleted; DedeUserID=123"))
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.HUYA, "yyuid=102938; guid=device_only"))
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.DOUYU, "acf_auth=deleted"))
        assertEquals("", PlatformWebLoginHelper.extractAuthFingerprint(Platform.KUAISHOU, "did=web_123; passToken=deleted"))

        // Canonical sorted lowercase core-auth fingerprints ignore volatile anti-bot / tracking cookies
        assertEquals(
            "dedeuserid=987654;sessdata=bili_sess_1",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.BILIBILI,
                "buvid3=abc; SESSDATA=bili_sess_1; bili_jct=csrf_1; DedeUserID=987654"
            )
        )
        assertEquals(
            "udb_biztoken=huya_tok_1;yyuid=102938",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.HUYA,
                "guid=dev_1; YYUID=102938; udb_biztoken=huya_tok_1; udb_cred=deleted"
            )
        )
        assertEquals(
            "acf_auth=douyu_tok_1;acf_uid=5566",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.DOUYU,
                "dy_did=dev_1; acf_uid=5566; ACF_AUTH=douyu_tok_1"
            )
        )
        assertEquals(
            "sessionid=dy_sess_a;sid_tt=dy_sid_a;uid_tt=10001",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.DOUYIN,
                "ttwid=1%7Cguest_v1; msToken=ms_v1; UID_TT=10001; SessionId=dy_sess_a; sid_tt=dy_sid_a; sessionid_ss=deleted"
            )
        )
        assertEquals(
            "kuaishou.live.web_st=ks_st_1;userid=778899",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.KUAISHOU,
                "did=web_1234; UserId=778899; kuaishou.live.web_st=ks_st_1; didv=1750000"
            )
        )

        // Scenario 1: Unauthenticated / guest -> New login => auto-completes (true)
        assertTrue(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYIN,
                initialCookie = "",
                currentCookie = "ttwid=1%7Cg; sessionid=dy_fresh_token; uid_tt=10001"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYIN,
                initialCookie = "ttwid=1%7Cg; __ac_nonce=06789; sessionid=deleted",
                currentCookie = "ttwid=1%7Cg; __ac_nonce=06789; sid_tt=dy_fresh_sid"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.BILIBILI,
                initialCookie = "buvid3=guest_only",
                currentCookie = "buvid3=guest_only; SESSDATA=bili_new; DedeUserID=667788"
            )
        )

        // Scenario 2: Already logged in & core auth session unchanged (even if volatile tokens rotate) => does NOT auto-dismiss (false)
        val initialLoggedInDouyin =
            "ttwid=ttwid_old; msToken=ms_old; __ac_signature=sig_old; sessionid=dy_user_a; sid_tt=dy_sid_a; uid_tt=10001"
        val refreshedSameSessionDouyin =
            "ttwid=ttwid_new; msToken=ms_new; __ac_signature=sig_new; SESSIONID=dy_user_a; sid_tt=dy_sid_a; uid_tt=10001"
        assertFalse(
            "Opening WebView with an existing session must not prematurely auto-close before account switch",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYIN,
                initialCookie = initialLoggedInDouyin,
                currentCookie = refreshedSameSessionDouyin
            )
        )

        // Scenario 3: Already logged in -> Switched to a new account token => auto-completes (true)
        val switchedAccountDouyin =
            "ttwid=ttwid_new; sessionid=dy_user_b; sid_tt=dy_sid_b; uid_tt=20002"
        assertTrue(
            "Switching to a new account inside WebView must trigger auto-completion",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYIN,
                initialCookie = initialLoggedInDouyin,
                currentCookie = switchedAccountDouyin
            )
        )

        // Scenario 4: Already logged in -> Logged out in WebView => does NOT auto-complete (false)
        assertFalse(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYIN,
                initialCookie = initialLoggedInDouyin,
                currentCookie = "ttwid=ttwid_new; sessionid=deleted; sid_tt=deleted"
            )
        )
    }
}
