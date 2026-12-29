package io.github.kasuganobot.stream.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.RecordingState
import io.github.kasuganobot.stream.core.model.StreamLine
import io.github.kasuganobot.stream.core.model.StreamQuality
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.model.buildRoomIdentityIndex
import io.github.kasuganobot.stream.core.model.findMatchingRoom
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import io.github.kasuganobot.stream.data.AppPreferencesRepository
import io.github.kasuganobot.stream.di.PlatformSessionCoordinator
import io.github.kasuganobot.stream.di.UiFeedCacheCoordinator
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouCookieHelper
import io.github.kasuganobot.stream.ui.components.UiFormatters
import io.github.kasuganobot.stream.ui.screens.ChatAutoScrollLogic
import io.github.kasuganobot.stream.ui.screens.DEFAULT_PLATFORM_SEARCH_ERROR
import io.github.kasuganobot.stream.ui.screens.DragActivationDecision
import io.github.kasuganobot.stream.ui.screens.PagedRoomFeedReducer
import io.github.kasuganobot.stream.ui.screens.PagedRoomFeedState
import io.github.kasuganobot.stream.ui.screens.SearchSessionReducer
import io.github.kasuganobot.stream.ui.screens.SearchSessionState
import io.github.kasuganobot.stream.ui.screens.decodeSavedCategory
import io.github.kasuganobot.stream.ui.screens.encodeSavedCategory
import io.github.kasuganobot.stream.ui.screens.executeAllPlatformSearch
import io.github.kasuganobot.stream.ui.screens.LoginHeaderBadgeTone
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import io.github.kasuganobot.stream.ui.screens.PlayerGestureGuard
import io.github.kasuganobot.stream.ui.screens.singlePanePlayerHeightDp
import io.github.kasuganobot.stream.ui.screens.useSideBySideRoom
import io.github.kasuganobot.stream.ui.screens.QrCodeGenerator
import io.github.kasuganobot.stream.ui.screens.ViewportDoubleTapAction
import io.github.kasuganobot.stream.ui.screens.formatAccountLoginSubtitle
import io.github.kasuganobot.stream.ui.screens.formatDirectJumpTargetTitle
import io.github.kasuganobot.stream.ui.screens.formatPartialRecordingWarning
import io.github.kasuganobot.stream.ui.screens.formatPlatformAuthPrimaryLine
import io.github.kasuganobot.stream.ui.screens.formatRecordingSavedToast
import io.github.kasuganobot.stream.ui.screens.formatRelativeCheckTime
import io.github.kasuganobot.stream.ui.screens.matchesRouteRoomId
import io.github.kasuganobot.stream.ui.screens.resolveExploreTopBadgeLabel
import io.github.kasuganobot.stream.ui.screens.resolveLoginSheetHeaderBadge
import io.github.kasuganobot.stream.ui.screens.resolveSearchLoginPromptPlatform
import io.github.kasuganobot.stream.ui.screens.summarizeManualAuthCheckResults
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColorForTheme
import io.github.kasuganobot.stream.ui.theme.brandColor
import io.github.kasuganobot.stream.ui.theme.onBrandContentColor
import io.github.kasuganobot.stream.ui.theme.resolvePureStreamColorScheme
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PureStreamUiTest {
    @Test
    fun recordingCountersDoNotReplaceTheRoomButSessionChangesAndFailuresDo() {
        val recording = RecordingState.Recording("a.flv", 123L, 0, 0)
        val opened = LiveRoomUiState().withRecordingTransition(recording)
        repeat(3_600) { second ->
            val update = recording.copy(bytesWritten = second * 2_500_000L, durationSec = second.toLong())
            assertTrue(opened === opened.withRecordingTransition(update))
        }
        val next = recording.copy(startedAtMs = 456)
        val changed = opened.withRecordingTransition(next)
        assertEquals(next, changed.recordingState)
        assertEquals(RecordingState.Idle, changed.withRecordingTransition(RecordingState.Idle).recordingState)
        val failure = RecordingState.Failed("存储空间不足")
        assertEquals(failure, changed.withRecordingTransition(failure).recordingState)
    }

    @Test
    fun stopDuringNetworkWaitKeepsTheCorrectOneTapRestartPath() {
        val initial = LiveRoomUiState(
            room = LiveRoom(Platform.HUYA, "3", title = "Live", streamerName = "Test"),
            isLoadingRoom = true, isResolvingStream = true, openingNetworkWait = OpeningNetworkWait.ROOM
        )
        assertTrue(initial.showPlaybackProgress)
        assertFalse(initial.canTapToResume)
        val stopped = initial.afterPlaybackStop()
        assertFalse(stopped.isLoadingRoom)
        assertFalse(stopped.canResumeRoom)
        assertFalse(stopped.showPlaybackProgress)
        assertEquals(null, stopped.openingNetworkWait)
        assertTrue(stopped.canRecheckRoom(0))
        assertTrue(stopped.canTapToResume)
        assertFalse(stopped.copy(errorMessage = "offline").canTapToResume)
        val resolved = initial.copy(isLoadingRoom = false, openingNetworkWait = OpeningNetworkWait.STREAM)
            .afterPlaybackStop()
        assertFalse(resolved.roomDetailFailed)
        assertTrue(resolved.canResumeRoom)
        assertTrue(resolved.canTapToResume)
        assertFalse(resolved.copy(isResolvingStream = true).canTapToResume)
        assertFalse(resolved.copy(roomRetryAtMs = 1000L).canTapToResume)
        assertFalse(resolved.copy(room = null).canTapToResume)
        val cachedOffline = initial.copy(
            room = initial.room!!.copy(status = LiveStatus.OFFLINE), isResolvingStream = false
        )
        assertTrue(cachedOffline.checkingOfflineRoom)
        assertTrue(cachedOffline.hasPlaybackRequest())
        assertTrue(cachedOffline.showPlaybackProgress)
        assertTrue(cachedOffline.afterPlaybackStop().canTapToResume)
        assertTrue(cachedOffline.afterPlaybackStop().canRecheckRoom(0))
    }

    @Test
    fun offlineRecheckWaitsForCooldownAndNeverStartsTwice() {
        val waiting = LiveRoomUiState(roomRetryAtMs = 6_000L)
        assertFalse(waiting.canRecheckRoom(5_999L))
        assertTrue(waiting.canRecheckRoom(6_000L))
        assertFalse(waiting.copy(isLoadingRoom = true).canRecheckRoom(7_000L))
        assertFalse(waiting.copy(isResolvingStream = true).canRecheckRoom(7_000L))
        assertFalse(LiveRoomUiState().canRecheckRoom(9_000L))
    }

    @Test
    fun unavailableRoomsNeverResumeChatAndPlayableReplaysStillDo() {
        val room = LiveRoom(Platform.BILIBILI, "3", title = "Test", streamerName = "Test")
        val active = LiveRoomUiState(room = room, danmakuConnected = true)
        val replay = active.copy(room = room.copy(status = LiveStatus.REPLAY))
        for (state in listOf(
            LiveRoomUiState(),
            active.copy(roomDetailFailed = true),
            active.copy(room = room.copy(status = LiveStatus.OFFLINE)),
            replay.copy(roomRetryAtMs = 5_000L)
        )) {
            assertFalse(state.canResumeRoom)
            assertEquals(null, state.chatConnection)
        }
        assertTrue(replay.canResumeRoom)
        assertEquals(true, replay.chatConnection)
        assertEquals(false, active.copy(danmakuConnected = false).chatConnection)
    }

    @Test
    fun playbackDetailsLeaveRecoveryControlsAccessibleAndAllowNormalPause() {
        val room = LiveRoom(Platform.HUYA, "3", title = "Test", streamerName = "Test", status = LiveStatus.LIVE)
        val source = StreamQuality("source", "原画")
        val line = StreamLine("main", "主线路")
        val stream = PlayableStream(
            room.platform, "3", "3", listOf(source), listOf(line), source, line, "https://example.test/main.flv"
        )
        val paused = LiveRoomUiState(room = room, stream = stream, hasPlayer = true)
        assertTrue(paused.canShowPlaybackDetails)
        assertFalse(paused.copy(hasPlayer = false).canShowPlaybackDetails)
        assertTrue(paused.copy(wantsPlayback = true, isPlaying = true).canShowPlaybackDetails)
        assertTrue(paused.copy(isBuffering = true).canShowPlaybackDetails)
        assertTrue(paused.copy(room = room.copy(status = LiveStatus.REPLAY)).canShowPlaybackDetails)
        for (state in listOf(
            paused.copy(stream = null), paused.copy(roomRetryAtMs = 3_000L),
            paused.copy(room = room.copy(status = LiveStatus.OFFLINE)),
            paused.copy(roomDetailFailed = true), paused.copy(resolveRetryAtMs = 3_000L),
            paused.copy(isInPictureInPicture = true), paused.copy(errorMessage = "decoder failed")
        )) assertFalse(state.canShowPlaybackDetails)
    }

    @Test
    fun roomDetailNetworkFailureAllowsANewLookupButNeverBypassesCooldown() {
        val failed = LiveRoomUiState(roomDetailFailed = true)
        assertTrue(failed.canRecheckRoom(0L))
        assertFalse(failed.copy(isLoadingRoom = true).canRecheckRoom(60_000L))
        assertFalse(failed.copy(roomRetryAtMs = 5_000L).canRecheckRoom(4_999L))
    }

    @Test
    fun failedQualityLookupDoesNotBlockTheActiveStreamOrMaskAPlayerError() {
        val room = LiveRoom(Platform.HUYA, "3", title = "Test", streamerName = "Test", status = LiveStatus.LIVE)
        val source = StreamQuality("source", "原画")
        val line = StreamLine("main", "主线路")
        val stream = PlayableStream(
            room.platform, "3", "3", listOf(source), listOf(line), source, line, "https://example.test/main.flv"
        )
        val playing = LiveRoomUiState(
            room = room, stream = stream, wantsPlayback = true, isPlaying = true, danmakuConnected = true
        )
        val switching = playing.copy(isResolvingStream = true)
        assertEquals(playing, switching.afterResolveFailure("failed", null, null))
        val intent = io.github.kasuganobot.stream.di.RoomPlaybackIntent().apply { request() }
        intent.pauseForBackground(wantsPlayback = true)
        val hidden = switching.copy(wantsPlayback = false, isPlaying = false)
        val continued = hidden.afterResolveFailure("late", null, null, intent.willResumeOnForeground)
        assertNull(continued.errorMessage)
        assertFalse(continued.isResolvingStream)
        assertFalse(continued.isResolveError)
        var resumes = 0
        intent.onForeground { resumes++ }
        assertEquals(1, resumes)
        assertFalse(intent.willResumeOnForeground)
        assertEquals(playing, continued.copy(wantsPlayback = true, isPlaying = true))
        intent.pauseForBackground(wantsPlayback = true)
        intent.stop()
        assertFalse(intent.willResumeOnForeground)
        val broken = switching.afterResolveFailure("failed", null, "decoder error")
        assertEquals("decoder error", broken.errorMessage)
        assertFalse(broken.isResolveError)
        val initial = LiveRoomUiState(room = room, isResolvingStream = true, danmakuConnected = true)
            .afterResolveFailure("failed", 6_000L, null)
        assertEquals("failed", initial.errorMessage)
        assertTrue(initial.isResolveError)
        assertFalse(initial.danmakuConnected)
        assertFalse(initial.canRetryResolve(5_999L))
        assertTrue(initial.canRetryResolve(6_000L))
    }

    @Test
    fun offlinePreviewShowsProgressOnlyWhileCheckingRoomStatus() {
        val offline = LiveRoom(Platform.HUYA, "3", title = "Test", streamerName = "Test", status = LiveStatus.OFFLINE)
        val state = LiveRoomUiState(room = offline, isLoadingRoom = true)
        assertTrue(state.checkingOfflineRoom)
        assertTrue(state.showPlaybackProgress)
        assertFalse(state.hasPlaybackRequest())
        assertFalse(state.copy(isLoadingRoom = false).showPlaybackProgress)
        assertFalse(state.copy(room = offline.copy(status = LiveStatus.LIVE)).showPlaybackProgress)
    }

    @Test
    fun resolveFailureCooldownHidesChatWithoutLockingOutCanResumeRoom() {
        val room = LiveRoom(Platform.BILIBILI, "3", title = "Test", streamerName = "Test", status = LiveStatus.LIVE)
        val failed = LiveRoomUiState(
            room = room,
            danmakuConnected = true,
            errorMessage = "解析直播流失败：超时",
            resolveRetryAtMs = 6_000L
        )
        assertTrue(failed.canResumeRoom)
        assertNull(failed.chatConnection)
        assertFalse(failed.canRetryResolve(5_999L))
        assertTrue(failed.canRetryResolve(6_000L))
        assertFalse(failed.copy(isLoadingRoom = true).canRetryResolve(7_000L))
        assertFalse(failed.copy(isResolvingStream = true).canRetryResolve(7_000L))

        val cleared = failed.copy(resolveRetryAtMs = null, errorMessage = null)
        assertTrue(cleared.canResumeRoom)
        assertEquals(true, cleared.chatConnection)
        assertTrue(cleared.canRetryResolve(0L))
    }

    @Test
    fun liveUnavailablePreservesLiveStatusAndUsesRoomRecheckCooldown() {
        val room = LiveRoom(Platform.HUYA, "777002", title = "Live", streamerName = "Tester", status = LiveStatus.LIVE)
        val unavailableLive = LiveRoomUiState(
            room = room,
            danmakuConnected = true,
            unavailableMessage = "当前直播暂无可播放地址",
            roomRetryAtMs = 6_000L
        )
        assertEquals(LiveStatus.LIVE, unavailableLive.room?.status)
        assertEquals("当前直播暂无可播放地址", unavailableLive.unavailableMessage)
        assertFalse(unavailableLive.canResumeRoom)
        assertNull(unavailableLive.chatConnection)
        assertFalse(unavailableLive.canRecheckRoom(5_999L))
        assertTrue(unavailableLive.canRecheckRoom(6_000L))
    }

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
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "yyuid=102938; udb_oar=huya_oar_tok"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "yyuid=102938; udb_c=huya_c_tok"
            )
        )
        assertFalse(
            "Huya nickname cookie udb_n without real credential token must not trigger premature auto-close",
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.HUYA,
                "yyuid=102938; udb_n=NicknameOnly"
            )
        )
        assertFalse(
            "Anonymous device cookie with only guid or unpaired yyuid must not count as logged in",
            PlatformWebLoginHelper.hasAuthenticatedToken(Platform.HUYA, "yyuid=102938; guid=device_only")
        )

        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_uid=5566; acf_auth=douyu_tok; acf_jwt_token=douyu_jwt_tok"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_auth=douyu_tok; LTP0=douyu_passport_ltp0"
            )
        )
        assertFalse(
            "Douyu passport wan_auth37wan or unpaired acf_auth/acf_uid must not prematurely close WebView",
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "wan_auth37wan=37wan_pre_tok; acf_uid=5566; dy_did=dev1"
            )
        )
        assertFalse(
            "Douyu acf_auth without acf_jwt_token or LTP0 must wait until complete H5/passport pair arrives",
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_uid=5566; acf_auth=douyu_tok"
            )
        )
        assertFalse(
            PlatformWebLoginHelper.hasAuthenticatedToken(
                Platform.DOUYU,
                "acf_auth=deleted; acf_jwt_token=douyu_jwt_tok"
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

        // Login-supported 5 domestic platforms support QR + WebView + Cookie login modes;
        // Login-free Twitch & Kick return supportsQrLogin == false and ignore cookie login
        val previewBridge = PreviewStreamUiBridge()
        for (p in Platform.loginSupportedEntries) {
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
        assertFalse(previewBridge.supportsQrLogin(Platform.TWITCH))
        assertFalse(previewBridge.supportsQrLogin(Platform.KICK))
        assertFalse(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.TWITCH, "auth-token=abc123"))
        assertFalse(PlatformWebLoginHelper.hasAuthenticatedToken(Platform.KICK, "session_token=abc123"))
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.TWITCH).isEmpty())
        assertTrue(PlatformWebLoginHelper.cookieProbeUrlsFor(Platform.KICK).isEmpty())
    }

    @Test
    fun listeningKeepsPiPOffAndPreservesOriginalQualityAndRecordingSource() {
        val source = StreamQuality("source", "原画")
        val low = StreamQuality("low", "流畅")
        val audio = StreamQuality("audio_only", "仅音频")
        val line = StreamLine("main", "主线路")
        val stream = PlayableStream(
            Platform.TWITCH, "live", "live", listOf(source, low, audio), listOf(line), low, line,
            "https://example.test/live.m3u8"
        )
        val state = LiveRoomUiState(
            room = LiveRoom(Platform.TWITCH, "live", title = "Music", streamerName = "Test"),
            stream = stream, isPlaying = true, hasSelectedAudio = true
        )
        assertTrue(state.canEnterPiP)
        assertTrue(state.copy(isPlaying = false, isBuffering = true).canEnterPiP)
        assertFalse(state.copy(stream = null).canEnterPiP)
        assertFalse(state.copy(roomDetailFailed = true).canEnterPiP)
        assertFalse(state.copy(isPlaying = false).canEnterPiP)
        assertTrue(state.canToggleListening)
        assertEquals(audio, state.dedicatedAudio)
        val separate = stream.copy(platform = Platform.KICK, qualities = listOf(source, low), audioOnlyQuality = audio)
        assertEquals(audio, state.copy(stream = separate).dedicatedAudio)
        val local = state.copy(videoTrackDisabled = true)
        assertTrue(local.isListening)
        assertFalse(local.canEnterPiP)
        assertFalse(state.copy(isInPictureInPicture = true).canToggleListening)
        assertNull(state.copy(recordingState = RecordingState.Recording("test", 0, 0, 0)).dedicatedAudio)
        assertNull(state.copy(isPlaying = false).dedicatedAudio)
        assertFalse(state.copy(isPlaying = false, hasSelectedAudio = false).canToggleListening)
        val native = state.copy(stream = stream.copy(currentQuality = audio), isBuffering = true)
        assertTrue(native.isListening)
        assertFalse(native.canEnterPiP)
        assertEquals(low, native.videoQualityForReturn("low"))
        assertEquals(source, native.videoQualityForReturn("missing"))
        assertNull(native.copy(stream = stream.copy(qualities = listOf(audio))).videoQualityForReturn(null))
        assertFalse(state.copy(isResolvingStream = true).canToggleListening)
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

        // Case-insensitive follow & pin matching for Twitch / Kick slugs in PreviewStreamUiBridge
        val twitchUpper = LiveRoom(
            platform = Platform.TWITCH,
            roomId = "Shroud",
            title = "VALORANT Ranked",
            streamerName = "shroud",
            status = LiveStatus.LIVE
        )
        val twitchLower = twitchUpper.copy(roomId = "shroud")
        bridge.toggleFollow(twitchUpper)
        assertTrue(bridge.followedRooms.value.any { it.platform == Platform.TWITCH && it.roomId == "Shroud" })
        bridge.togglePinRoom(Platform.TWITCH, "shroud")
        assertTrue(bridge.followedRooms.value.first { it.platform == Platform.TWITCH }.isPinned)
        bridge.toggleFollow(twitchLower)
        assertFalse(bridge.followedRooms.value.any { it.platform == Platform.TWITCH })

        // Login-free platforms ignore savePlatformCookie and verifyAllPlatformSessions in PreviewStreamUiBridge
        runBlocking {
            bridge.savePlatformCookie(Platform.TWITCH, "auth-token=ignored")
            bridge.savePlatformCookie(Platform.KICK, "session=ignored")
            assertNull(bridge.platformCookies.value[Platform.TWITCH])
            assertNull(bridge.platformCookies.value[Platform.KICK])
            val verified = bridge.verifyAllPlatformSessions(force = true)
            assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, verified[Platform.TWITCH]?.status)
            assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, verified[Platform.KICK]?.status)
        }
    }

    @Test
    fun shortLandscapeRoomKeepsChatAfterNavigationRail() {
        assertTrue(useSideBySideRoom(784f - 80f, 353f))
        assertTrue(useSideBySideRoom(560f, 360f))
        assertTrue(useSideBySideRoom(680f - 80f, 353f))
        assertTrue(useSideBySideRoom(559f, 360f))
        assertTrue(useSideBySideRoom(480f, 320f))
        assertTrue(useSideBySideRoom(479f, 320f))
        assertFalse(useSideBySideRoom(410f, 320f))
        assertEquals(156f, singlePanePlayerHeightDp(410f, 320f))
        assertEquals(180f, singlePanePlayerHeightDp(320f, 690f))
        assertFalse(useSideBySideRoom(480f, 560f))
        assertFalse(useSideBySideRoom(360f, 480f))
        assertFalse(useSideBySideRoom(411f, 914f))
        assertFalse(useSideBySideRoom(600f, 800f))
        assertTrue(useSideBySideRoom(680f, 960f))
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
    fun viewportDoubleTapEntersFullscreenOnlyInPortraitAndNeverTriggersInLandscapeOrLocked() {
        assertEquals(
            ViewportDoubleTapAction.ENTER_FULLSCREEN,
            PlayerGestureGuard.resolveDoubleTapAction(
                isFullscreen = false,
                isWideWindow = false,
                isTouchLocked = false
            )
        )
        assertEquals(
            ViewportDoubleTapAction.NONE,
            PlayerGestureGuard.resolveDoubleTapAction(
                isFullscreen = true,
                isWideWindow = false,
                isTouchLocked = false
            )
        )
        assertEquals(
            ViewportDoubleTapAction.NONE,
            PlayerGestureGuard.resolveDoubleTapAction(
                isFullscreen = true,
                isWideWindow = true,
                isTouchLocked = false
            )
        )
        assertEquals(
            ViewportDoubleTapAction.NONE,
            PlayerGestureGuard.resolveDoubleTapAction(
                isFullscreen = false,
                isWideWindow = true,
                isTouchLocked = false
            )
        )
        assertEquals(
            ViewportDoubleTapAction.NONE,
            PlayerGestureGuard.resolveDoubleTapAction(
                isFullscreen = false,
                isWideWindow = false,
                isTouchLocked = true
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
    fun sevenPlatformMetadataAdaptiveBrandColorsShareUrlsAndReferersAreComplete() {
        assertEquals(
            listOf(
                Platform.BILIBILI,
                Platform.HUYA,
                Platform.DOUYU,
                Platform.DOUYIN,
                Platform.KUAISHOU,
                Platform.TWITCH,
                Platform.KICK
            ),
            Platform.entries
        )
        assertEquals(
            listOf(
                Platform.BILIBILI,
                Platform.HUYA,
                Platform.DOUYU,
                Platform.DOUYIN,
                Platform.KUAISHOU
            ),
            Platform.loginSupportedEntries
        )
        for (p in Platform.loginSupportedEntries) {
            assertTrue(p.supportsAccountLogin)
        }
        assertFalse(Platform.TWITCH.supportsAccountLogin)
        assertFalse(Platform.KICK.supportsAccountLogin)

        assertEquals(Platform.BILIBILI, Platform.fromId("bilibili"))
        assertEquals(Platform.HUYA, Platform.fromId("HUYA"))
        assertEquals(Platform.DOUYU, Platform.fromId("douyu"))
        assertEquals(Platform.DOUYIN, Platform.fromId("Douyin"))
        assertEquals(Platform.KUAISHOU, Platform.fromId("KUAISHOU"))
        assertEquals(Platform.TWITCH, Platform.fromId("twitch"))
        assertEquals(Platform.TWITCH, Platform.fromId("TWITCH"))
        assertEquals(Platform.KICK, Platform.fromId("kick"))
        assertEquals(Platform.KICK, Platform.fromId("KICK"))
        assertNull(Platform.fromId("unknown"))

        assertEquals(Color(0xFFFB7299), Platform.BILIBILI.brandColor())
        assertEquals(Color(0xFFFF9500), Platform.HUYA.brandColor())
        assertEquals(Color(0xFFFF5D23), Platform.DOUYU.brandColor())
        assertEquals(Color(0xFFFE2C55), Platform.DOUYIN.brandColor())
        assertEquals(Color(0xFFFF4906), Platform.KUAISHOU.brandColor())
        assertEquals(Color(0xFF9146FF), Platform.TWITCH.brandColor())
        assertEquals(Color(0xFF53FC18), Platform.KICK.brandColor())

        // Adaptive brand colors across dark & light themes
        assertEquals(Color(0xFF53FC18), Platform.KICK.adaptiveBrandColorForTheme(isDark = true))
        assertEquals(Color(0xFF158800), Platform.KICK.adaptiveBrandColorForTheme(isDark = false))
        assertEquals(Color(0xFFA970FF), Platform.TWITCH.adaptiveBrandColorForTheme(isDark = true))
        assertEquals(Color(0xFF9146FF), Platform.TWITCH.adaptiveBrandColorForTheme(isDark = false))
        for (domestic in Platform.loginSupportedEntries) {
            assertEquals(domestic.brandColor(), domestic.adaptiveBrandColorForTheme(isDark = true))
            assertEquals(domestic.brandColor(), domestic.adaptiveBrandColorForTheme(isDark = false))
        }

        // High-contrast foreground content color on solid brand fills
        assertEquals(Color(0xFF071A04), Platform.KICK.brandColor().onBrandContentColor())
        assertEquals(Color.White, Platform.KICK.adaptiveBrandColorForTheme(isDark = false).onBrandContentColor())
        assertEquals(Color.White, Platform.TWITCH.brandColor().onBrandContentColor())
        assertEquals(Color.White, Platform.TWITCH.adaptiveBrandColorForTheme(isDark = true).onBrandContentColor())
        for (domestic in Platform.loginSupportedEntries) {
            assertEquals(Color.White, domestic.brandColor().onBrandContentColor())
        }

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
        assertEquals("https://www.twitch.tv/shroud", UiFormatters.platformRoomShareUrl(Platform.TWITCH, "shroud"))
        assertEquals("https://kick.com/xqc", UiFormatters.platformRoomShareUrl(Platform.KICK, "xqc"))

        assertEquals("https://live.bilibili.com/", UiFormatters.platformReferer(Platform.BILIBILI))
        assertEquals("https://www.huya.com/", UiFormatters.platformReferer(Platform.HUYA))
        assertEquals("https://www.douyu.com/", UiFormatters.platformReferer(Platform.DOUYU))
        assertEquals("https://live.douyin.com/", UiFormatters.platformReferer(Platform.DOUYIN))
        assertEquals("https://live.kuaishou.com/", UiFormatters.platformReferer(Platform.KUAISHOU))
        assertEquals("https://www.twitch.tv/", UiFormatters.platformReferer(Platform.TWITCH))
        assertEquals("https://kick.com/", UiFormatters.platformReferer(Platform.KICK))
        assertEquals("https://live.bilibili.com/", UiFormatters.platformReferer(null))

        // Explore top-bar responsive badge prevents 360dp small-screen ellipsis truncation
        assertEquals("全网七大平台聚合", resolveExploreTopBadgeLabel(availableWidthDp = 208f, fontScale = 1f))
        assertEquals("全网七大平台聚合", resolveExploreTopBadgeLabel(availableWidthDp = 240f, fontScale = 1.15f))
        assertEquals("B站·虎牙·斗鱼·抖音·快手·Twitch·Kick", resolveExploreTopBadgeLabel(availableWidthDp = 250f, fontScale = 1f))
        assertEquals(
            "B站 · 虎牙 · 斗鱼 · 抖音 · 快手 · Twitch · Kick",
            resolveExploreTopBadgeLabel(availableWidthDp = 320f, fontScale = 1f)
        )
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

        // Twitch URLs, player embeds, shorthand prefixes, lowercase normalization, and reserved/non-live filtering
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "shroud"),
            RoomInputParser.parseUrlOrPrefixed("https://www.twitch.tv/Shroud")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "shroud"),
            RoomInputParser.parseUrlOrPrefixed("twitch.tv/Shroud")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "caedrel"),
            RoomInputParser.parseUrlOrPrefixed("https://m.twitch.tv/caedrel")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "riotgames"),
            RoomInputParser.parseUrlOrPrefixed("https://player.twitch.tv/?channel=riotgames")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "riotgames"),
            RoomInputParser.parseUrlOrPrefixed("https://player.twitch.tv/?parent=twitch.tv&channel=riotgames")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "riotgames"),
            RoomInputParser.parseUrlOrPrefixed("player.twitch.tv/?parent=twitch.tv&channel=RiotGames")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "shroud"),
            RoomInputParser.parseUrlOrPrefixed("https://www.twitch.tv/popout/Shroud/chat")
        )
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://www.twitch.tv/directory"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("twitch.tv/directory"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://www.twitch.tv/shroud/clip/abc"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("twitch.tv/shroud/clip/abc"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://www.twitch.tv/shroud/videos"))
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "shroud"),
            RoomInputParser.parseUrlOrPrefixed("twitch:Shroud")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "caedrel"),
            RoomInputParser.parseUrlOrPrefixed("tw Caedrel")
        )
        assertEquals(
            DirectRoomTarget(Platform.TWITCH, "faker"),
            RoomInputParser.parseUrlOrPrefixed("ttv:Faker")
        )

        // Kick URLs, shorthand prefixes, lowercase normalization, and reserved/non-live filtering
        assertEquals(
            DirectRoomTarget(Platform.KICK, "xqc"),
            RoomInputParser.parseUrlOrPrefixed("https://kick.com/xQc")
        )
        assertEquals(
            DirectRoomTarget(Platform.KICK, "xqc"),
            RoomInputParser.parseUrlOrPrefixed("kick.com/xQc")
        )
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://kick.com/categories"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("kick.com/categories"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://kick.com/xqc/clips"))
        assertNull(RoomInputParser.parseUrlOrPrefixed("https://kick.com/xqc/videos"))
        assertEquals(
            DirectRoomTarget(Platform.KICK, "xqc"),
            RoomInputParser.parseUrlOrPrefixed("kick xQc")
        )
        assertEquals(
            DirectRoomTarget(Platform.KICK, "xqc"),
            RoomInputParser.parseUrlOrPrefixed("kick:xQc")
        )
        assertEquals(
            DirectRoomTarget(Platform.KICK, "trainwreckstv"),
            RoomInputParser.parseUrlOrPrefixed("kk:TrainwrecksTV")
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
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.TWITCH, phoneWidthDp))
            assertFalse(PlatformWebLoginHelper.shouldDefaultToWebLogin(Platform.KICK, phoneWidthDp))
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
            "acf_auth=douyu_tok_1;acf_jwt_token=douyu_jwt_1;acf_uid=5566",
            PlatformWebLoginHelper.extractAuthFingerprint(
                Platform.DOUYU,
                "dy_did=dev_1; wan_auth37wan=pre_tok; acf_uid=5566; ACF_AUTH=douyu_tok_1; acf_jwt_token=douyu_jwt_1"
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

        // Scenario 5: Douyu, Huya, and Kuaishou anti-premature-close protections in WebView
        assertFalse(
            "Douyu passport wan_auth37wan intermediate cookie must NOT auto-close WebView",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYU,
                initialCookie = "",
                currentCookie = "dy_did=dev_1; wan_auth37wan=passport_stage_1"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.DOUYU,
                initialCookie = "dy_did=dev_1; wan_auth37wan=passport_stage_1",
                currentCookie = "dy_did=dev_1; wan_auth37wan=passport_stage_1; acf_auth=auth_ok; acf_jwt_token=jwt_ok"
            )
        )

        assertFalse(
            "Huya udb_n nickname cookie alone must NOT auto-close WebView",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.HUYA,
                initialCookie = "",
                currentCookie = "yyuid=102938; udb_n=PureStreamUser"
            )
        )
        assertTrue(
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.HUYA,
                initialCookie = "",
                currentCookie = "yyuid=102938; udb_n=PureStreamUser; udb_oar=oar_secret_token"
            )
        )

        val ksPassTokenOnly = "did=web_1234; passToken=ks_master_pass_token; userId=7788"
        assertTrue(
            "Manual extract button remains enabled when Kuaishou passToken is present",
            PlatformWebLoginHelper.hasAuthenticatedToken(Platform.KUAISHOU, ksPassTokenOnly)
        )
        assertFalse(
            "Kuaishou WebView auto-close must wait for kuaishou.live.web_st after SSO redirect",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.KUAISHOU,
                initialCookie = "",
                currentCookie = ksPassTokenOnly
            )
        )
        assertTrue(
            "Kuaishou WebView auto-closes once kuaishou.live.web_st is issued",
            PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = Platform.KUAISHOU,
                initialCookie = "",
                currentCookie = "$ksPassTokenOnly; kuaishou.live.web_st=ks_live_web_st_ready"
            )
        )
    }

    @Test
    fun platformSessionCoordinatorNeverFalseKillsValidSessionOnTransientErrorAndHandlesCasRenewal() = runBlocking {
        val tempDir = Files.createTempDirectory("purestream_auth_coord_test").toFile()
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = dsScope) {
                File(tempDir, "coord_prefs.preferences_pb")
            }
            val prefsRepo = AppPreferencesRepository(dataStore = store, scope = dsScope)
            prefsRepo.awaitLoaded()

            var nowEpochMs = 1_760_000_000_000L
            var monoNowMs = 10_000L
            val inspectHandlers = HashMap<Platform, suspend (String) -> PlatformSessionCheckResult>()

            val extractors = Platform.entries.map { p ->
                object : LivePlatformExtractor {
                    override val platform: Platform = p
                    override suspend fun getPopularRooms(page: Int) = Result.success(emptyList<LiveRoom>())
                    override suspend fun getCategories() = Result.success(emptyList<LiveCategoryGroup>())
                    override suspend fun getCategoryRooms(category: LiveCategory, page: Int) = Result.success(emptyList<LiveRoom>())
                    override suspend fun searchRooms(keyword: String, page: Int) = Result.success(emptyList<LiveRoom>())
                    override suspend fun getRoomDetail(roomId: String) = Result.failure<LiveRoom>(UnsupportedOperationException())
                    override suspend fun resolvePlayableStream(
                        roomId: String,
                        preferredQualityId: String?,
                        preferredLineId: String?
                    ) = Result.failure<PlayableStream>(UnsupportedOperationException())
                    override fun createDanmakuClient(room: LiveRoom): DanmakuClient = object : DanmakuClient {
                        override val events = emptyFlow<io.github.kasuganobot.stream.core.model.DanmakuEvent>()
                        override fun connect() {}
                        override fun disconnect() {}
                    }
                    override suspend fun inspectAndRenewSession(
                        rawCookie: String,
                        allowRenewal: Boolean
                    ): PlatformSessionCheckResult {
                        val handler = inspectHandlers[p]
                        return handler?.invoke(rawCookie) ?: PlatformSessionCheckResult.TransientError("unconfigured")
                    }
                }
            }

            val coordinator = PlatformSessionCoordinator(
                authStore = prefsRepo,
                registry = LivePlatformRegistry(extractors),
                ioDispatcher = Dispatchers.Default,
                nowEpochMsProvider = { nowEpochMs },
                monotonicNowMsProvider = { monoNowMs }
            )

            // 1. Valid session verified cleanly
            prefsRepo.setCookie(Platform.BILIBILI, "SESSDATA=valid_v1; DedeUserID=42")
            inspectHandlers[Platform.BILIBILI] = {
                PlatformSessionCheckResult.Valid(
                    accountName = "春日野穹",
                    accountId = "42",
                    expiresAtEpochSec = 1_765_000_000L
                )
            }
            val validHealth = coordinator.verifyPlatformSession(Platform.BILIBILI, force = true)
            assertEquals(PlatformAuthStatus.VALID, validHealth.status)
            assertEquals("春日野穹", validHealth.accountName)
            assertEquals("42", validHealth.accountId)

            // 2. ZERO FALSE-POSITIVE IRON RULE: TransientError or thrown IOException NEVER downgrades VALID to EXPIRED!
            nowEpochMs += 60_000L
            monoNowMs += 60_000L
            inspectHandlers[Platform.BILIBILI] = {
                PlatformSessionCheckResult.TransientError("DNS timeout / HTTP 503")
            }
            val afterTransient = coordinator.verifyPlatformSession(Platform.BILIBILI, force = true)
            assertEquals(PlatformAuthStatus.VALID, afterTransient.status)
            assertFalse(afterTransient.hasExpiredAlert)
            assertEquals("春日野穹", afterTransient.accountName)
            assertEquals("42", afterTransient.accountId)
            assertEquals(nowEpochMs, afterTransient.lastCheckedAtEpochMs)

            nowEpochMs += 30_000L
            monoNowMs += 30_000L
            inspectHandlers[Platform.BILIBILI] = {
                throw IOException("Socket timeout")
            }
            val afterException = coordinator.verifyPlatformSession(Platform.BILIBILI, force = true)
            assertEquals(PlatformAuthStatus.VALID, afterException.status)
            assertEquals("春日野穹", afterException.accountName)

            // 3. Silent auto-renewal atomically updates cookie via CAS and records auto-renewed timestamp & message
            prefsRepo.setCookie(Platform.DOUYU, "acf_auth=old_auth; acf_jwt_token=old_jwt; LTP0=ltp0_ok")
            nowEpochMs += 60_000L
            monoNowMs += 60_000L
            inspectHandlers[Platform.DOUYU] = {
                PlatformSessionCheckResult.Valid(
                    updatedCookie = "acf_auth=renewed_auth; acf_jwt_token=renewed_jwt; LTP0=ltp0_ok",
                    autoRenewed = true,
                    accountName = "斗鱼续期用户",
                    accountId = "9999"
                )
            }
            val renewedHealth = coordinator.verifyPlatformSession(Platform.DOUYU, force = true)
            assertEquals(PlatformAuthStatus.VALID, renewedHealth.status)
            assertEquals("acf_auth=renewed_auth; acf_jwt_token=renewed_jwt; LTP0=ltp0_ok", prefsRepo.getCookie(Platform.DOUYU))
            assertEquals(nowEpochMs, renewedHealth.lastAutoRenewedAtEpochMs)
            assertEquals("凭证已自动续期", renewedHealth.statusMessage)

            // 4. Concurrent logout mid-inspection discards stale Valid renewal result
            val enteredInspection = CompletableDeferred<Unit>()
            val allowFinishInspection = CompletableDeferred<Unit>()
            inspectHandlers[Platform.DOUYU] = {
                enteredInspection.complete(Unit)
                allowFinishInspection.await()
                PlatformSessionCheckResult.Valid(
                    updatedCookie = "acf_auth=zombie_auth; acf_jwt_token=zombie_jwt",
                    autoRenewed = true,
                    accountName = "僵尸会话"
                )
            }
            val inflightVerify = async {
                coordinator.verifyPlatformSession(Platform.DOUYU, force = true)
            }
            enteredInspection.await()
            assertEquals(PlatformAuthStatus.VERIFYING, prefsRepo.getAuthHealth(Platform.DOUYU).status)
            prefsRepo.clearCookie(Platform.DOUYU)
            allowFinishInspection.complete(Unit)
            val afterConcurrentLogout = inflightVerify.await()
            assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, afterConcurrentLogout.status)
            assertEquals("", prefsRepo.getCookie(Platform.DOUYU))

            // 5. Authoritative Expired preserves previous accountName / accountId for UI alert
            nowEpochMs += 120_000L
            monoNowMs += 120_000L
            inspectHandlers[Platform.BILIBILI] = {
                PlatformSessionCheckResult.Expired(reason = "账号已在其他设备退出登录")
            }
            val expiredBili = coordinator.verifyPlatformSession(Platform.BILIBILI, force = true)
            assertEquals(PlatformAuthStatus.EXPIRED, expiredBili.status)
            assertTrue(expiredBili.hasExpiredAlert)
            assertEquals("春日野穹", expiredBili.accountName)
            assertEquals("42", expiredBili.accountId)
            assertEquals("账号已在其他设备退出登录", expiredBili.statusMessage)

            // 6. Passive auth anomaly 60s per-platform debounce & cookie match check
            prefsRepo.setCookie(Platform.DOUYIN, "sessionid=dy_active")
            var douyinCheckCalls = 0
            inspectHandlers[Platform.DOUYIN] = {
                douyinCheckCalls++
                PlatformSessionCheckResult.Expired(reason = "抖音 sessionid 已过期", previousAccountName = "抖音达人")
            }
            // Mismatched cookie anomaly is ignored
            assertNull(
                coordinator.handleAuthAnomaly(
                    PlatformAuthAnomaly(Platform.DOUYIN, "sessionid=some_other_old_cookie", "mismatch")
                )
            )
            assertEquals(0, douyinCheckCalls)

            // Matching cookie triggers immediate authoritative verification
            val anomalyRes1 = coordinator.handleAuthAnomaly(
                PlatformAuthAnomaly(Platform.DOUYIN, "sessionid=dy_active", "guest fallback")
            )
            assertEquals(1, douyinCheckCalls)
            assertEquals(PlatformAuthStatus.EXPIRED, anomalyRes1?.status)
            assertEquals("抖音达人", anomalyRes1?.accountName)

            // Second anomaly 20s later (< 60s cooldown) is debounced
            monoNowMs += 20_000L
            val anomalyResDebounced = coordinator.handleAuthAnomaly(
                PlatformAuthAnomaly(Platform.DOUYIN, "sessionid=dy_active", "repeated fallback")
            )
            assertNull(anomalyResDebounced)
            assertEquals(1, douyinCheckCalls)

            // After 60s cooldown elapses, next anomaly is allowed
            monoNowMs += 45_000L
            val anomalyResAfterCooldown = coordinator.handleAuthAnomaly(
                PlatformAuthAnomaly(Platform.DOUYIN, "sessionid=dy_active", "post-cooldown check")
            )
            assertNotNull(anomalyResAfterCooldown)
            assertEquals(2, douyinCheckCalls)
        } finally {
            dsScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun foregroundRecheckPolicyAndAuthUiFormattersBehaveAsSpecified() {
        val nowSec = 1_760_000_000L
        val cookies = mapOf(Platform.BILIBILI to "SESSDATA=ok")
        val healthyMap = mapOf(
            Platform.BILIBILI to PlatformAuthHealth(
                platform = Platform.BILIBILI,
                status = PlatformAuthStatus.VALID,
                accountName = "流光用户",
                accountId = "10086",
                lastCheckedAtEpochMs = nowSec * 1000L,
                lastAutoRenewedAtEpochMs = nowSec * 1000L,
                expiresAtEpochSec = nowSec + 7200L
            )
        )

        // Healthy & checked 10 minutes ago -> skip foreground check
        assertFalse(
            PlatformSessionCoordinator.shouldRunForegroundAuthCheck(
                cookies = cookies,
                healthMap = healthyMap,
                lastFullCheckMonotonicMs = 100_000L,
                nowMonotonicMs = 100_000L + 10 * 60_000L,
                nowEpochSec = nowSec
            )
        )
        // Elapsed >= 30 minutes -> run foreground check
        assertTrue(
            PlatformSessionCoordinator.shouldRunForegroundAuthCheck(
                cookies = cookies,
                healthMap = healthyMap,
                lastFullCheckMonotonicMs = 100_000L,
                nowMonotonicMs = 100_000L + 30 * 60_000L,
                nowEpochSec = nowSec
            )
        )
        // Expires within <= 15 minutes -> run foreground check even if checked 2 minutes ago
        val expiringSoonMap = mapOf(
            Platform.BILIBILI to healthyMap.getValue(Platform.BILIBILI).copy(
                expiresAtEpochSec = nowSec + 10 * 60L
            )
        )
        assertTrue(
            PlatformSessionCoordinator.shouldRunForegroundAuthCheck(
                cookies = cookies,
                healthMap = expiringSoonMap,
                lastFullCheckMonotonicMs = 100_000L,
                nowMonotonicMs = 100_000L + 2 * 60_000L,
                nowEpochSec = nowSec
            )
        )
        // Configured UNVERIFIED platform -> run foreground check immediately
        val unverifiedMap = mapOf(
            Platform.BILIBILI to PlatformAuthHealth(
                platform = Platform.BILIBILI,
                status = PlatformAuthStatus.UNVERIFIED
            )
        )
        assertTrue(
            PlatformSessionCoordinator.shouldRunForegroundAuthCheck(
                cookies = cookies,
                healthMap = unverifiedMap,
                lastFullCheckMonotonicMs = 100_000L,
                nowMonotonicMs = 100_000L + 1_000L,
                nowEpochSec = nowSec
            )
        )

        // Login sheet header badge alignment
        val validBadge = resolveLoginSheetHeaderBadge(
            existingCookie = "SESSDATA=ok",
            authHealth = healthyMap.getValue(Platform.BILIBILI)
        )
        assertEquals(LoginHeaderBadgeTone.VALID, validBadge?.tone)
        assertEquals("已登录 · 流光用户", validBadge?.label)

        val expiredHealth = PlatformAuthHealth(
            platform = Platform.DOUYU,
            status = PlatformAuthStatus.EXPIRED,
            accountName = "老斗鱼迷",
            accountId = "5566"
        )
        val expiredBadge = resolveLoginSheetHeaderBadge(
            existingCookie = "acf_auth=old",
            authHealth = expiredHealth
        )
        assertEquals(LoginHeaderBadgeTone.EXPIRED, expiredBadge?.tone)
        assertEquals("凭证已过期 · 请重新登录", expiredBadge?.label)

        val pendingBadge = resolveLoginSheetHeaderBadge(
            existingCookie = "acf_auth=unverified",
            authHealth = PlatformAuthHealth(Platform.DOUYU, PlatformAuthStatus.VERIFYING)
        )
        assertEquals(LoginHeaderBadgeTone.PENDING, pendingBadge?.tone)
        assertEquals("已存凭证 · 校验中", pendingBadge?.label)
        assertNull(resolveLoginSheetHeaderBadge(existingCookie = "", authHealth = null))

        // Profile row formatters & manual check summary
        assertEquals("已登录 · 流光用户 (10086)", formatPlatformAuthPrimaryLine(healthyMap.getValue(Platform.BILIBILI)))
        assertEquals("登录已过期 · 老斗鱼迷 (5566)(已降级游客)", formatPlatformAuthPrimaryLine(expiredHealth))
        assertEquals("刚刚", formatRelativeCheckTime(checkedAtEpochMs = 1_000_000L, nowEpochMs = 1_025_000L))
        assertEquals("12分钟前", formatRelativeCheckTime(checkedAtEpochMs = 1_000_000L, nowEpochMs = 1_000_000L + 12 * 60_000L))
        assertEquals(
            "检测完成：斗鱼 登录已过期，1 个平台有效",
            summarizeManualAuthCheckResults(healthyMap + (Platform.DOUYU to expiredHealth))
        )

        // Search login prompt resolution
        assertEquals(
            Platform.DOUYIN,
            resolveSearchLoginPromptPlatform(
                selectedPlatform = Platform.DOUYIN,
                platformErrors = mapOf(Platform.DOUYIN to "抖音搜索需先登录账号"),
                globalError = null,
                authHealthMap = emptyMap(),
                isDisplayedResultEmpty = true
            )
        )
        assertEquals(
            Platform.DOUYU,
            resolveSearchLoginPromptPlatform(
                selectedPlatform = Platform.DOUYU,
                platformErrors = emptyMap(),
                globalError = null,
                authHealthMap = mapOf(Platform.DOUYU to expiredHealth),
                isDisplayedResultEmpty = true
            )
        )
        assertNull(
            resolveSearchLoginPromptPlatform(
                selectedPlatform = Platform.BILIBILI,
                platformErrors = emptyMap(),
                globalError = null,
                authHealthMap = healthyMap,
                isDisplayedResultEmpty = true
            )
        )

        // Login-free platforms (Twitch & Kick) 100% never report auth alerts or prompt login
        val bogusTwitchExpired = PlatformAuthHealth(
            platform = Platform.TWITCH,
            status = PlatformAuthStatus.EXPIRED,
            statusMessage = "ignored"
        )
        val bogusKickInvalid = PlatformAuthHealth(
            platform = Platform.KICK,
            status = PlatformAuthStatus.INVALID_FORMAT,
            statusMessage = "ignored"
        )
        assertEquals(
            "当前尚未登录任何平台账号",
            summarizeManualAuthCheckResults(
                mapOf(
                    Platform.TWITCH to bogusTwitchExpired,
                    Platform.KICK to bogusKickInvalid
                )
            )
        )
        assertEquals(
            "检测完成：已登录的 1 个平台均有效（1 个已自动续期）",
            summarizeManualAuthCheckResults(
                healthyMap + mapOf(
                    Platform.TWITCH to bogusTwitchExpired,
                    Platform.KICK to bogusKickInvalid
                )
            )
        )
        val nonRenewedHealthyMap = mapOf(
            Platform.BILIBILI to healthyMap.getValue(Platform.BILIBILI).copy(lastAutoRenewedAtEpochMs = 0L)
        )
        assertEquals(
            "检测完成：已登录的 1 个平台凭证均有效",
            summarizeManualAuthCheckResults(
                nonRenewedHealthyMap + mapOf(
                    Platform.TWITCH to bogusTwitchExpired,
                    Platform.KICK to bogusKickInvalid
                )
            )
        )

        assertNull(
            resolveSearchLoginPromptPlatform(
                selectedPlatform = Platform.TWITCH,
                platformErrors = mapOf(Platform.TWITCH to "请先登录 Twitch 账号"),
                globalError = "需要登录",
                authHealthMap = mapOf(Platform.TWITCH to bogusTwitchExpired),
                isDisplayedResultEmpty = true
            )
        )
        assertNull(
            resolveSearchLoginPromptPlatform(
                selectedPlatform = Platform.KICK,
                platformErrors = mapOf(Platform.KICK to "Kick 搜索需要登录"),
                globalError = "需要登录",
                authHealthMap = mapOf(Platform.KICK to bogusKickInvalid),
                isDisplayedResultEmpty = true
            )
        )
        assertNull(
            resolveSearchLoginPromptPlatform(
                selectedPlatform = null,
                platformErrors = mapOf(
                    Platform.TWITCH to "请先登录 Twitch",
                    Platform.KICK to "请先登录 Kick"
                ),
                globalError = "需要登录",
                authHealthMap = mapOf(
                    Platform.TWITCH to bogusTwitchExpired,
                    Platform.KICK to bogusKickInvalid
                ),
                isDisplayedResultEmpty = true
            )
        )
    }

    @Test
    fun previewBridgeForceRefreshDefaultsAndSavedCategoryCodecRoundTripCleanly() = runBlocking {
        val douyinRoom = LiveRoom(
            platform = Platform.DOUYIN,
            roomId = "889900",
            title = "抖音高清直播",
            streamerName = "测试主播"
        )
        val bridge: StreamUiBridge = PreviewStreamUiBridge(
            initialFollowed = listOf(douyinRoom.copy(isFollowed = true)),
            initialExplore = listOf(douyinRoom)
        )

        // Default & explicit forceRefresh / force arguments compile and execute cleanly
        assertEquals(1, bridge.loadExploreRooms(platform = null).getOrThrow().size)
        assertEquals(1, bridge.loadExploreRooms(platform = Platform.DOUYIN, page = 1, forceRefresh = true).getOrThrow().size)
        assertTrue(bridge.loadCategories(Platform.DOUYIN).getOrThrow().isEmpty())
        assertTrue(bridge.loadCategories(Platform.DOUYIN, forceRefresh = true).getOrThrow().isEmpty())

        val category = LiveCategory(
            platform = Platform.DOUYIN,
            id = "cat_fps",
            parentId = "grp_game",
            name = "无畏契约",
            parentName = "游戏竞技",
            iconUrl = "https://example.com/icon.png"
        )
        assertTrue(bridge.loadCategoryRooms(category).getOrThrow().isEmpty())
        assertTrue(bridge.loadCategoryRooms(category, page = 1, forceRefresh = true).getOrThrow().isEmpty())
        assertEquals(1, bridge.refreshFollowedRooms().getOrThrow().size)
        assertEquals(1, bridge.refreshFollowedRooms(force = false).getOrThrow().size)

        // CategoriesScreen rememberSaveable codec preserves exact sub-category across navigation Back
        assertTrue(encodeSavedCategory(null).isEmpty())
        assertNull(decodeSavedCategory(emptyList()))
        val encoded = encodeSavedCategory(category)
        assertEquals(6, encoded.size)
        assertEquals(category, decodeSavedCategory(encoded))
    }

    @Test
    fun roomIdentityIndexAndMatchesRouteRoomIdHandleBilibiliShortIdsAndRejectZeroCollisions() {
        val savedShortRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "100",
            realRoomId = "200",
            title = "B站短号直播间",
            streamerName = "测试主播",
            isFollowed = true,
            isPinned = true
        )
        val exploreRealRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "200",
            realRoomId = "200",
            title = "B站短号直播间",
            streamerName = "测试主播"
        )
        val index = listOf(savedShortRoom).buildRoomIdentityIndex()
        val matched = index.findMatchingRoom(exploreRealRoom)
        assertNotNull("Saved short-id room (100 -> real 200) must match real-id room 200", matched)
        assertEquals("100", matched?.roomId)
        assertTrue(matched?.isPinned == true)

        // Reverse direction via extraData["short_id"]
        val roomWithShortExtra = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "200",
            realRoomId = "200",
            title = "B站直播间",
            streamerName = "测试主播",
            extraData = mapOf("short_id" to "100")
        )
        assertTrue(roomWithShortExtra.matchesRouteRoomId(Platform.BILIBILI, "100"))
        assertTrue(roomWithShortExtra.matchesRouteRoomId(Platform.BILIBILI, "200"))

        // Guard against "0" collisions (Bilibili uses short_id = "0" when no short ID exists)
        val roomA = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "10001",
            realRoomId = "10001",
            title = "Room A",
            streamerName = "A",
            extraData = mapOf("short_id" to "0")
        )
        val roomB = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "20002",
            realRoomId = "0",
            title = "Room B",
            streamerName = "B",
            extraData = mapOf("short_id" to "0")
        )
        assertFalse(roomA.matchesRouteRoomId(Platform.BILIBILI, "0"))
        assertFalse(roomB.matchesRouteRoomId(Platform.BILIBILI, "0"))
        val zeroGuardIndex = listOf(roomA).buildRoomIdentityIndex()
        assertNull("Two rooms with short_id=0 / realRoomId=0 must never collide", zeroGuardIndex.findMatchingRoom(roomB))

        // Explicit setFollow(target, true) on an already-followed aliased room never accidentally unfollows
        val bridge = PreviewStreamUiBridge(initialFollowed = listOf(savedShortRoom))
        bridge.setFollow(exploreRealRoom, follow = true)
        assertEquals(1, bridge.followedRooms.value.size)
        bridge.setFollow(exploreRealRoom, follow = false)
        assertTrue(bridge.followedRooms.value.isEmpty())
    }

    @Test
    fun searchSessionRejectsLateResultsHandlesNullErrorMessagesAndRestoresSavedQueryWithoutEmptyFlash() = runBlocking {
        val roomA = LiveRoom(Platform.BILIBILI, "101", title = "A 直播", streamerName = "主播A")
        val roomB = LiveRoom(Platform.HUYA, "202", title = "B 直播", streamerName = "主播B")

        // 1. Search A starts (slow), Search B starts and completes first, Search A arrives late -> ignored!
        var state = SearchSessionState()
        val startA = SearchSessionReducer.startSearch(state, "关键词A")
        state = startA.state
        assertTrue(state.isSearching)
        assertEquals("关键词A", state.activeQuery)

        val startB = SearchSessionReducer.startSearch(state, "关键词B")
        state = startB.state
        assertEquals("关键词B", state.activeQuery)

        val outcomesB = Platform.entries.associateWith { p ->
            Result.success(if (p == Platform.HUYA) listOf(roomB) else emptyList())
        }
        state = SearchSessionReducer.completeSearch(state, startB.requestSeq, outcomesB)
        assertFalse(state.isSearching)
        assertEquals("关键词B", state.loadedQuery)
        assertEquals(listOf(roomB), state.resultsByPlatform[Platform.HUYA])

        // Late completion AND late failure from Search A are completely rejected
        val outcomesA = Platform.entries.associateWith { p ->
            Result.success(if (p == Platform.BILIBILI) listOf(roomA) else emptyList())
        }
        val afterLateA = SearchSessionReducer.completeSearch(state, startA.requestSeq, outcomesA)
        assertEquals(state, afterLateA)
        assertEquals("关键词B", afterLateA.loadedQuery)
        assertEquals(listOf(roomB), afterLateA.resultsByPlatform[Platform.HUYA])
        assertTrue(afterLateA.resultsByPlatform[Platform.BILIBILI].orEmpty().isEmpty())

        val afterLateAFail = SearchSessionReducer.failSearch(afterLateA, startA.requestSeq, IOException("late failure"))
        assertEquals(afterLateA, afterLateAFail)

        // 2. Coroutine race with executeAllPlatformSearch + CompletableDeferred
        val gateA = CompletableDeferred<Unit>()
        val deferredA = async {
            executeAllPlatformSearch("英雄联盟") { p, _, _ ->
                if (p == Platform.BILIBILI) gateA.await()
                Result.success(if (p == Platform.BILIBILI) listOf(roomA) else emptyList())
            }
        }
        val startRaceA = SearchSessionReducer.startSearch(SearchSessionState(), "英雄联盟")
        val startRaceB = SearchSessionReducer.startSearch(startRaceA.state, "王者荣耀")
        val outcomesRaceB = executeAllPlatformSearch("王者荣耀") { p, _, _ ->
            Result.success(if (p == Platform.HUYA) listOf(roomB) else emptyList())
        }
        var raceState = SearchSessionReducer.completeSearch(startRaceB.state, startRaceB.requestSeq, outcomesRaceB)
        gateA.complete(Unit)
        raceState = SearchSessionReducer.completeSearch(raceState, startRaceA.requestSeq, deferredA.await())
        assertEquals("王者荣耀", raceState.loadedQuery)
        assertEquals(listOf(roomB), raceState.resultsByPlatform[Platform.HUYA])

        // 3. All platforms fail with null / blank exception messages -> still records error & global searchError
        val startFail = SearchSessionReducer.startSearch(SearchSessionState(), "断网关键词")
        val nullMsgOutcomes = Platform.entries.associateWith { p ->
            Result.failure<List<LiveRoom>>(if (p == Platform.BILIBILI) IOException() else IOException("   "))
        }
        val failedState = SearchSessionReducer.completeSearch(startFail.state, startFail.requestSeq, nullMsgOutcomes)
        assertFalse(failedState.isSearching)
        assertEquals(Platform.entries.size, failedState.platformSearchErrors.size)
        for (p in Platform.entries) {
            assertEquals(DEFAULT_PLATFORM_SEARCH_ERROR, failedState.platformSearchErrors[p])
        }
        assertNotNull("All-platform failure must set global searchError even when messages are null/blank", failedState.searchError)

        // 4. Restored submittedQuery = "英雄联盟" with empty in-memory SearchSessionState
        val restoredState = SearchSessionState()
        assertTrue(
            "Restored query with empty in-memory results must be treated as pending re-query",
            restoredState.needsRestoreQuery("英雄联盟")
        )
        assertTrue(
            "Restored query must render searching state immediately (no 1-frame empty flash)",
            restoredState.isEffectivelySearching("英雄联盟")
        )
        val restoredStart = SearchSessionReducer.startSearch(restoredState, "英雄联盟")
        assertFalse(restoredStart.state.needsRestoreQuery("英雄联盟"))
        assertTrue(restoredStart.state.isEffectivelySearching("英雄联盟"))
        val restoredDone = SearchSessionReducer.completeSearch(restoredStart.state, restoredStart.requestSeq, outcomesA)
        assertFalse(restoredDone.needsRestoreQuery("英雄联盟"))
        assertFalse(restoredDone.isEffectivelySearching("英雄联盟"))
        assertEquals(listOf(roomA), restoredDone.resultsByPlatform[Platform.BILIBILI])

        // 5. Cancelling active search bumps token and rejects late completion
        val cancelledStart = SearchSessionReducer.startSearch(SearchSessionState(), "取消词")
        val cancelledState = SearchSessionReducer.cancelActiveSearch(cancelledStart.state)
        assertFalse(cancelledState.isSearching)
        assertEquals(
            cancelledState,
            SearchSessionReducer.completeSearch(cancelledState, cancelledStart.requestSeq, outcomesA)
        )
    }

    @Test
    fun pagedRoomFeedReducerPreventsRefreshAppendRacesPreservesRoomsOnRefreshFailureAndSupportsAppendRetry() {
        fun room(id: String) = LiveRoom(Platform.BILIBILI, id, title = "Room $id", streamerName = "Streamer $id")

        // 1. Initial load page 1 succeeds, then advance to page 3
        val s0 = PagedRoomFeedState()
        val r1 = PagedRoomFeedReducer.startRefresh(s0)!!
        assertTrue(r1.state.isInitialLoading)
        assertFalse(r1.state.isRefreshing)
        var state = PagedRoomFeedReducer.completeRefresh(r1.state, r1.token, Result.success(listOf(room("1"), room("2"))))
        assertEquals(1, state.currentPage)
        assertEquals(listOf("1", "2"), state.rooms.map { it.roomId })
        assertTrue(state.canAutoLoadMore)

        // Start page 4 append (simulating user scrolled to page 3 previously)
        state = state.copy(currentPage = 3)
        val appendPage4 = PagedRoomFeedReducer.startAppend(state, page = 4)!!
        state = appendPage4.state
        assertTrue(state.isLoadingMore)
        assertEquals(4, appendPage4.page)

        // Pull-to-refresh starts while page 4 is still in flight
        val refresh2 = PagedRoomFeedReducer.startRefresh(state)!!
        state = refresh2.state
        assertFalse(state.isInitialLoading)
        assertTrue(state.isRefreshing)
        assertFalse(state.isLoadingMore)

        // Scenario A: Old page 4 append completes WHILE page 1 refresh is still running -> ignored, isRefreshing stays true!
        val afterMidRefreshAppend = PagedRoomFeedReducer.completeAppend(
            state = state,
            generation = appendPage4.generation,
            token = appendPage4.token,
            page = appendPage4.page,
            result = Result.success(listOf(room("401")))
        )
        assertTrue("Stale append finishing mid-refresh must NOT clear isRefreshing", afterMidRefreshAppend.isRefreshing)
        assertEquals(listOf("1", "2"), afterMidRefreshAppend.rooms.map { it.roomId })

        // Fresh page 1 refresh completes
        state = PagedRoomFeedReducer.completeRefresh(
            state = afterMidRefreshAppend,
            token = refresh2.token,
            result = Result.success(listOf(room("fresh_1")))
        )
        assertFalse(state.isRefreshing)
        assertEquals(1, state.currentPage)
        assertEquals(listOf("fresh_1"), state.rooms.map { it.roomId })

        // Scenario B: Old page 4 response arrives AFTER fresh page 1 refresh completed -> completely ignored!
        val afterLatePage4 = PagedRoomFeedReducer.completeAppend(
            state = state,
            generation = appendPage4.generation,
            token = appendPage4.token,
            page = appendPage4.page,
            result = Result.success(listOf(room("stale_401")))
        )
        assertEquals(1, afterLatePage4.currentPage)
        assertEquals(listOf("fresh_1"), afterLatePage4.rooms.map { it.roomId })

        // Scenario C: Page 1 refresh fails when rooms are already populated -> previous rooms preserved & refreshError set!
        val refresh3 = PagedRoomFeedReducer.startRefresh(afterLatePage4)!!
        assertNull("Appending must be refused while refresh is active", PagedRoomFeedReducer.startAppend(refresh3.state))
        val afterRefreshFail = PagedRoomFeedReducer.completeRefresh(
            state = refresh3.state,
            token = refresh3.token,
            result = Result.failure(IOException("网络连接超时"))
        )
        assertFalse(afterRefreshFail.isRefreshing)
        assertEquals(listOf("fresh_1"), afterRefreshFail.rooms.map { it.roomId })
        assertEquals(1, afterRefreshFail.currentPage)
        assertTrue(afterRefreshFail.hasMore)
        assertEquals("网络连接超时", afterRefreshFail.refreshError)
        assertNull(afterRefreshFail.appendError)

        // Scenario D: Page 2 append fails -> appendError set, hasMore stays true, auto-load pauses, manual retry of page 2 succeeds!
        val appendPage2 = PagedRoomFeedReducer.startAppend(afterRefreshFail, page = afterRefreshFail.nextAppendPage)!!
        assertEquals(2, appendPage2.page)
        val afterAppendFail = PagedRoomFeedReducer.completeAppend(
            state = appendPage2.state,
            generation = appendPage2.generation,
            token = appendPage2.token,
            page = appendPage2.page,
            result = Result.failure(IOException("分页请求失败"))
        )
        assertFalse(afterAppendFail.isLoadingMore)
        assertEquals("分页请求失败", afterAppendFail.appendError)
        assertTrue("Failed append must keep hasMore = true for manual retry", afterAppendFail.hasMore)
        assertFalse("Auto-load-more must pause while appendError != null", afterAppendFail.canAutoLoadMore)
        assertEquals(2, afterAppendFail.nextAppendPage)

        val retryPage2 = PagedRoomFeedReducer.startAppend(afterAppendFail, page = afterAppendFail.nextAppendPage)!!
        assertEquals(2, retryPage2.page)
        assertNull(retryPage2.state.appendError)
        val afterRetrySuccess = PagedRoomFeedReducer.completeAppend(
            state = retryPage2.state,
            generation = retryPage2.generation,
            token = retryPage2.token,
            page = retryPage2.page,
            result = Result.success(listOf(room("fresh_1"), room("page2_room")))
        )
        assertNull(afterRetrySuccess.appendError)
        assertEquals(2, afterRetrySuccess.currentPage)
        assertEquals(listOf("fresh_1", "page2_room"), afterRetrySuccess.rooms.map { it.roomId })
        assertTrue(afterRetrySuccess.hasMore)
        assertTrue(afterRetrySuccess.canAutoLoadMore)

        // Scenario E: Empty initial load failure (e.g. all-platform explore error with blank message) sets fallback refreshError
        val emptyStart = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val emptyFail = PagedRoomFeedReducer.completeRefresh(
            state = emptyStart.state,
            token = emptyStart.token,
            result = Result.failure(IOException()),
            defaultErrorMessage = "加载热门直播失败，请检查网络连接"
        )
        assertTrue(emptyFail.rooms.isEmpty())
        assertEquals("加载热门直播失败，请检查网络连接", emptyFail.refreshError)
    }

    @Test
    fun pagedRoomFeedRejectsStaleRetryAfterRefreshSoPagesAreNeverSkipped() {
        fun room(id: String) = LiveRoom(Platform.BILIBILI, id, title = "Room $id", streamerName = "Streamer $id")

        // Before Page 1 loads (currentPage == 0), startAppend must be rejected
        assertNull(
            "Cannot append before Page 1 has loaded",
            PagedRoomFeedReducer.startAppend(PagedRoomFeedState(), page = 2)
        )

        // Generation 1: load Pages 1, 2, 3 cleanly
        val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        var state = PagedRoomFeedReducer.completeRefresh(
            state = r1.state,
            token = r1.token,
            result = Result.success(listOf(room("g1_p1")))
        )
        assertEquals(1L, state.refreshGeneration)
        assertEquals(1, state.currentPage)
        assertEquals(2, state.nextAppendPage)

        val a2 = PagedRoomFeedReducer.startAppend(state, page = state.nextAppendPage, expectedGeneration = state.refreshGeneration)!!
        state = PagedRoomFeedReducer.completeAppend(a2.state, a2.generation, a2.token, a2.page, Result.success(listOf(room("g1_p2"))))
        val a3 = PagedRoomFeedReducer.startAppend(state, page = state.nextAppendPage, expectedGeneration = state.refreshGeneration)!!
        state = PagedRoomFeedReducer.completeAppend(a3.state, a3.generation, a3.token, a3.page, Result.success(listOf(room("g1_p3"))))
        assertEquals(1L, state.refreshGeneration)
        assertEquals(3, state.currentPage)
        assertEquals(4, state.nextAppendPage)

        // Page 4 fails in generation 1 -> retry footer captures page = 4, generation = 1
        val a4FailStart = PagedRoomFeedReducer.startAppend(state, page = state.nextAppendPage, expectedGeneration = state.refreshGeneration)!!
        assertEquals(4, a4FailStart.page)
        val failedPage4State = PagedRoomFeedReducer.completeAppend(
            state = a4FailStart.state,
            generation = a4FailStart.generation,
            token = a4FailStart.token,
            page = a4FailStart.page,
            result = Result.failure(IOException("第4页超时"))
        )
        assertEquals(3, failedPage4State.currentPage)
        assertEquals(1L, failedPage4State.refreshGeneration)
        assertEquals(4, failedPage4State.nextAppendPage)
        assertNotNull(failedPage4State.appendError)

        val staleCapturedPage = failedPage4State.nextAppendPage
        val staleCapturedGeneration = failedPage4State.refreshGeneration

        // Valid retry in the SAME generation (page = 4, expectedGeneration = 1) succeeds cleanly
        val validRetryStart = PagedRoomFeedReducer.startAppend(
            state = failedPage4State,
            page = staleCapturedPage,
            expectedGeneration = staleCapturedGeneration
        )
        assertNotNull("Valid retry in same generation must succeed", validRetryStart)
        assertEquals(4, validRetryStart!!.page)
        assertEquals(1L, validRetryStart.generation)
        assertNull(validRetryStart.state.appendError)
        assertTrue(validRetryStart.state.isLoadingMore)
        val retriedPage4State = PagedRoomFeedReducer.completeAppend(
            state = validRetryStart.state,
            generation = validRetryStart.generation,
            token = validRetryStart.token,
            page = validRetryStart.page,
            result = Result.success(listOf(room("g1_p4")))
        )
        assertEquals(4, retriedPage4State.currentPage)
        assertEquals(5, retriedPage4State.nextAppendPage)
        assertNull(retriedPage4State.appendError)
        assertEquals(listOf("g1_p1", "g1_p2", "g1_p3", "g1_p4"), retriedPage4State.rooms.map { it.roomId })

        // Duplicate/replayed completion of Page 4 is ignored (idempotent)
        assertEquals(
            retriedPage4State,
            PagedRoomFeedReducer.completeAppend(
                state = retriedPage4State,
                generation = validRetryStart.generation,
                token = validRetryStart.token,
                page = validRetryStart.page,
                result = Result.success(listOf(room("dup_p4")))
            )
        )

        // Exact Codex repro: from failedPage4State (gen 1, currentPage = 3, appendError != null),
        // Page 1 refresh commits to generation 2 (currentPage = 1, nextAppendPage = 2)
        val r2 = PagedRoomFeedReducer.startRefresh(failedPage4State)!!
        val refreshedGen2 = PagedRoomFeedReducer.completeRefresh(
            state = r2.state,
            token = r2.token,
            result = Result.success(listOf(room("g2_p1")))
        )
        assertEquals(2L, refreshedGen2.refreshGeneration)
        assertEquals(1, refreshedGen2.currentPage)
        assertEquals(2, refreshedGen2.nextAppendPage)
        assertNull(refreshedGen2.appendError)

        // Stale retry callback fires with captured page = 4 (both without and with expectedGeneration = 1) -> REJECTED!
        assertNull(
            "Stale retry with page=4 after refresh to currentPage=1 must be rejected even without expectedGeneration",
            PagedRoomFeedReducer.startAppend(refreshedGen2, page = staleCapturedPage)
        )
        assertNull(
            "Stale retry with page=4 and expectedGeneration=1 must be rejected after refresh to generation=2",
            PagedRoomFeedReducer.startAppend(
                state = refreshedGen2,
                page = staleCapturedPage,
                expectedGeneration = staleCapturedGeneration
            )
        )
        assertNull(
            "Skipped page=4 must still be rejected even if caller passes current generation=2",
            PagedRoomFeedReducer.startAppend(
                state = refreshedGen2,
                page = staleCapturedPage,
                expectedGeneration = refreshedGen2.refreshGeneration
            )
        )
        assertNull(
            "Stale retry with matching page=2 from earlier generation=1 must be rejected after refresh to generation=2",
            PagedRoomFeedReducer.startAppend(
                state = refreshedGen2,
                page = refreshedGen2.nextAppendPage,
                expectedGeneration = staleCapturedGeneration
            )
        )
        assertNull(
            "Regressing page=2 when currentPage=3 must be rejected",
            PagedRoomFeedReducer.startAppend(
                state = failedPage4State,
                page = 2,
                expectedGeneration = failedPage4State.refreshGeneration
            )
        )

        // State remains untouched and normal sequential Page 2 append in generation 2 works cleanly
        assertEquals(1, refreshedGen2.currentPage)
        assertFalse(refreshedGen2.isLoadingMore)
        assertEquals(listOf("g2_p1"), refreshedGen2.rooms.map { it.roomId })

        val validGen2Page2 = PagedRoomFeedReducer.startAppend(
            state = refreshedGen2,
            page = refreshedGen2.nextAppendPage,
            expectedGeneration = refreshedGen2.refreshGeneration
        )
        assertNotNull("Valid Page 2 append in generation 2 must succeed", validGen2Page2)
        assertEquals(2, validGen2Page2!!.page)
        assertEquals(2L, validGen2Page2.generation)
        val afterGen2Page2 = PagedRoomFeedReducer.completeAppend(
            state = validGen2Page2.state,
            generation = validGen2Page2.generation,
            token = validGen2Page2.token,
            page = validGen2Page2.page,
            result = Result.success(listOf(room("g2_p2")))
        )
        assertEquals(2, afterGen2Page2.currentPage)
        assertEquals(listOf("g2_p1", "g2_p2"), afterGen2Page2.rooms.map { it.roomId })
    }

    @Test
    fun recordingFeedbackDistinguishesCompleteAndPartialRecordings() {
        val completeItem = RecordedVideoItem(
            id = "rec_1",
            platform = Platform.BILIBILI,
            roomId = "6",
            streamerName = "主播",
            title = "完整场次",
            fileName = "full.flv",
            uriString = "content://recordings/1",
            sizeBytes = 10_485_760L,
            durationSec = 120L,
            createdAtMs = 1_760_000_000_000L
        )
        assertNull(formatPartialRecordingWarning(completeItem))
        assertEquals(
            "直播录像已保存：full.flv (10.0 MB)",
            formatRecordingSavedToast(RecordingState.Saved(completeItem))
        )

        val partialWithWarning = completeItem.copy(
            id = "rec_2",
            fileName = "partial.flv",
            isPartial = true,
            warning = "写入磁盘失败"
        )
        assertEquals("写入磁盘失败", formatPartialRecordingWarning(partialWithWarning))
        assertEquals(
            "写入磁盘失败，已保留部分录像：partial.flv (10.0 MB)",
            formatRecordingSavedToast(RecordingState.Saved(partialWithWarning))
        )

        val partialWithoutWarning = completeItem.copy(
            id = "rec_3",
            fileName = "partial_nowarn.flv",
            isPartial = true,
            warning = null
        )
        assertEquals("录制中途中断，已保留部分片段", formatPartialRecordingWarning(partialWithoutWarning))
        assertEquals(
            "录制过程出现异常，已保留部分录像：partial_nowarn.flv (10.0 MB)",
            formatRecordingSavedToast(RecordingState.Saved(partialWithoutWarning))
        )
    }

    @Test
    fun pagedRoomFeedPageOverloadsPreserveHasMoreAcrossDedupEmptyPagesAndCapConsecutiveEmptyAutoAppends() = runBlocking {
        fun room(id: String) = LiveRoom(Platform.TWITCH, id, title = "Stream $id", streamerName = id)

        // 1. Page 1 -> dedup-empty Page 2 (hasMore=true) -> Page 3 ([unique_p3], hasMore=false)
        val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        var state = PagedRoomFeedReducer.completeRefreshPage(
            state = r1.state,
            token = r1.token,
            result = Result.success(RoomPageResult(rooms = listOf(room("repeated")), hasMore = true))
        )
        assertEquals(1, state.currentPage)
        assertTrue(state.hasMore)
        assertEquals(0, state.consecutiveEmptyAppends)
        assertTrue(state.canAutoLoadMore)
        assertFalse(state.needsManualLoadMore)

        val a2 = PagedRoomFeedReducer.startAppend(state, page = state.nextAppendPage, expectedGeneration = state.refreshGeneration)!!
        state = PagedRoomFeedReducer.completeAppendPage(
            state = a2.state,
            generation = a2.generation,
            token = a2.token,
            page = a2.page,
            result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
        )
        assertEquals(2, state.currentPage)
        assertEquals(listOf("repeated"), state.rooms.map { it.roomId })
        assertTrue("Dedup-empty intermediate page with hasMore=true must keep hasMore=true", state.hasMore)
        assertEquals(1, state.consecutiveEmptyAppends)
        assertTrue(state.canAutoLoadMore)
        assertFalse(state.needsManualLoadMore)

        val a3 = PagedRoomFeedReducer.startAppend(state, page = state.nextAppendPage, expectedGeneration = state.refreshGeneration)!!
        state = PagedRoomFeedReducer.completeAppendPage(
            state = a3.state,
            generation = a3.generation,
            token = a3.token,
            page = a3.page,
            result = Result.success(RoomPageResult(rooms = listOf(room("unique_p3")), hasMore = false))
        )
        assertEquals(3, state.currentPage)
        assertEquals(listOf("repeated", "unique_p3"), state.rooms.map { it.roomId })
        assertFalse(state.hasMore)
        assertEquals(0, state.consecutiveEmptyAppends)
        assertFalse(state.canAutoLoadMore)
        assertFalse(state.needsManualLoadMore)

        // 2. Refresh with explicit hasMore=false on non-empty Page 1 stops pagination immediately
        val rEnd = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val endedOnP1 = PagedRoomFeedReducer.completeRefreshPage(
            state = rEnd.state,
            token = rEnd.token,
            result = Result.success(RoomPageResult(rooms = listOf(room("only_one")), hasMore = false))
        )
        assertFalse(endedOnP1.hasMore)
        assertFalse(endedOnP1.canAutoLoadMore)
        assertNull(PagedRoomFeedReducer.startAppend(endedOnP1))

        // 3. Pathological server returning consecutive dedup-empty pages with hasMore=true hits MAX_AUTO_SKIP_EMPTY_PAGES cap
        val rCap = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        var capState = PagedRoomFeedReducer.completeRefreshPage(
            state = rCap.state,
            token = rCap.token,
            result = Result.success(RoomPageResult(rooms = listOf(room("loop_chan")), hasMore = true))
        )
        for (emptyIdx in 1..PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES) {
            assertTrue("Before reaching cap ($emptyIdx), auto-load must remain active", capState.canAutoLoadMore)
            val step = PagedRoomFeedReducer.startAppend(capState, page = capState.nextAppendPage, expectedGeneration = capState.refreshGeneration)!!
            capState = PagedRoomFeedReducer.completeAppendPage(
                state = step.state,
                generation = step.generation,
                token = step.token,
                page = step.page,
                result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
            )
            assertEquals(emptyIdx, capState.consecutiveEmptyAppends)
            assertTrue(capState.hasMore)
        }
        assertFalse("Auto-pagination MUST stop once consecutiveEmptyAppends reaches cap", capState.canAutoLoadMore)
        assertTrue("Manual load-more fallback MUST activate once auto-skip cap is reached", capState.needsManualLoadMore)

        // Failed pull-to-refresh on a capped feed preserves consecutiveEmptyAppends so it never re-triggers runaway auto-skip
        val failedRefreshStart = PagedRoomFeedReducer.startRefresh(capState)!!
        val afterFailedRefresh = PagedRoomFeedReducer.completeRefreshPage(
            state = failedRefreshStart.state,
            token = failedRefreshStart.token,
            result = Result.failure(IOException("transient error"))
        )
        assertEquals(PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES, afterFailedRefresh.consecutiveEmptyAppends)
        assertFalse(afterFailedRefresh.canAutoLoadMore)
        assertTrue(afterFailedRefresh.needsManualLoadMore)

        // Manual append past the cap is still permitted; another empty page stays single-step manual
        val manualEmpty = PagedRoomFeedReducer.startAppend(
            afterFailedRefresh,
            page = afterFailedRefresh.nextAppendPage,
            expectedGeneration = afterFailedRefresh.refreshGeneration
        )!!
        val afterManualEmpty = PagedRoomFeedReducer.completeAppendPage(
            state = manualEmpty.state,
            generation = manualEmpty.generation,
            token = manualEmpty.token,
            page = manualEmpty.page,
            result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
        )
        assertEquals(PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES + 1, afterManualEmpty.consecutiveEmptyAppends)
        assertFalse(afterManualEmpty.canAutoLoadMore)
        assertTrue(afterManualEmpty.needsManualLoadMore)

        // Manual append returning a new room resets consecutiveEmptyAppends to 0 and restores auto-load!
        val manualRecovered = PagedRoomFeedReducer.startAppend(
            afterManualEmpty,
            page = afterManualEmpty.nextAppendPage,
            expectedGeneration = afterManualEmpty.refreshGeneration
        )!!
        val afterManualRecovered = PagedRoomFeedReducer.completeAppendPage(
            state = manualRecovered.state,
            generation = manualRecovered.generation,
            token = manualRecovered.token,
            page = manualRecovered.page,
            result = Result.success(RoomPageResult(rooms = listOf(room("new_room_after_cap")), hasMore = true))
        )
        assertEquals(0, afterManualRecovered.consecutiveEmptyAppends)
        assertTrue(afterManualRecovered.canAutoLoadMore)
        assertFalse(afterManualRecovered.needsManualLoadMore)

        // Error on append resets consecutiveEmptyAppends to 0 and pauses both auto & manual-skip buttons in favor of retry button
        val errStep = PagedRoomFeedReducer.startAppend(afterManualRecovered)!!
        val afterErr = PagedRoomFeedReducer.completeAppendPage(
            state = errStep.state,
            generation = errStep.generation,
            token = errStep.token,
            page = errStep.page,
            result = Result.failure(IOException("timeout"))
        )
        assertEquals(0, afterErr.consecutiveEmptyAppends)
        assertNotNull(afterErr.appendError)
        assertFalse(afterErr.canAutoLoadMore)
        assertFalse(afterErr.needsManualLoadMore)

        // Default StreamUiBridge.loadExploreRoomPage / loadCategoryRoomPage wrap legacy methods cleanly
        val previewBridge: StreamUiBridge = PreviewStreamUiBridge(initialExplore = listOf(room("preview_1")))
        val previewExplore = previewBridge.loadExploreRoomPage(Platform.TWITCH, page = 1).getOrThrow()
        assertEquals(listOf("preview_1"), previewExplore.rooms.map { it.roomId })
        assertNull(previewExplore.hasMore)
        val previewCategory = previewBridge.loadCategoryRoomPage(
            LiveCategory(Platform.TWITCH, id = "valorant", parentId = "twitch_top", name = "VALORANT"),
            page = 1
        ).getOrThrow()
        assertTrue(previewCategory.rooms.isEmpty())
        assertNull(previewCategory.hasMore)
    }

    @Test
    fun uiFeedCacheCoordinatorLoadRoomPagePreservesHasMoreAcrossTtlCacheHits() = runBlocking {
        var nowMs = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = UiFeedCacheCoordinator(
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                clockMs = { nowMs }
            )
            val followedIds = HashSet<String>()
            val annotator: (List<LiveRoom>) -> List<LiveRoom> = { rooms ->
                rooms.map { it.copy(isFollowed = it.roomId in followedIds) }
            }
            val r1 = LiveRoom(Platform.TWITCH, "shroud", title = "Live", streamerName = "shroud")
            val category = LiveCategory(Platform.TWITCH, id = "valorant", parentId = "twitch_top", name = "VALORANT")

            // 1) Explore Page 1 caches RoomPageResult(rooms, hasMore=false) and preserves hasMore on TTL cache hit
            var exploreCalls = 0
            val e1 = coordinator.loadExploreRoomPage(Platform.TWITCH, page = 1, forceRefresh = false, annotator = annotator) {
                exploreCalls++
                Result.success(RoomPageResult(rooms = listOf(r1), hasMore = false))
            }.getOrThrow()
            assertEquals(1, exploreCalls)
            assertEquals(false, e1.hasMore)
            assertFalse(e1.rooms.single().isFollowed)

            followedIds.add("shroud")
            nowMs += 5_000L
            val e1Cached = coordinator.loadExploreRoomPage(Platform.TWITCH, page = 1, forceRefresh = false, annotator = annotator) {
                exploreCalls++
                Result.success(RoomPageResult(rooms = listOf(r1), hasMore = true))
            }.getOrThrow()
            assertEquals("TTL cache hit must not invoke network fetcher", 1, exploreCalls)
            assertEquals("TTL cache hit must preserve cached hasMore=false", false, e1Cached.hasMore)
            assertTrue("TTL cache hit must re-run follow-state annotator", e1Cached.rooms.single().isFollowed)

            // Explore Page 2 bypasses Page 1 cache and preserves hasMore=true on dedup-empty intermediate page
            val e2 = coordinator.loadExploreRoomPage(Platform.TWITCH, page = 2, forceRefresh = false, annotator = annotator) {
                exploreCalls++
                Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
            }.getOrThrow()
            assertEquals(2, exploreCalls)
            assertTrue(e2.rooms.isEmpty())
            assertEquals(true, e2.hasMore)

            // 2) Category Page 1 caches RoomPageResult(rooms, hasMore=true) and preserves hasMore on TTL cache hit
            var categoryCalls = 0
            val c1 = coordinator.loadCategoryRoomPage(category, page = 1, forceRefresh = false, annotator = annotator) {
                categoryCalls++
                Result.success(RoomPageResult(rooms = listOf(r1), hasMore = true))
            }.getOrThrow()
            assertEquals(1, categoryCalls)
            assertEquals(true, c1.hasMore)

            nowMs += 5_000L
            val c1Cached = coordinator.loadCategoryRoomPage(category, page = 1, forceRefresh = false, annotator = annotator) {
                categoryCalls++
                Result.success(RoomPageResult(rooms = emptyList(), hasMore = false))
            }.getOrThrow()
            assertEquals(1, categoryCalls)
            assertEquals("Category TTL cache hit must preserve hasMore=true", true, c1Cached.hasMore)
            assertTrue(c1Cached.rooms.single().isFollowed)

            // Force refresh updates cached hasMore atomically
            val c1Forced = coordinator.loadCategoryRoomPage(category, page = 1, forceRefresh = true, annotator = annotator) {
                categoryCalls++
                Result.success(RoomPageResult(rooms = listOf(r1), hasMore = false))
            }.getOrThrow()
            assertEquals(2, categoryCalls)
            assertEquals(false, c1Forced.hasMore)

            val c1AfterForce = coordinator.loadCategoryRoomPage(category, page = 1, forceRefresh = false, annotator = annotator) {
                categoryCalls++
                Result.success(RoomPageResult(rooms = listOf(r1), hasMore = true))
            }.getOrThrow()
            assertEquals(2, categoryCalls)
            assertEquals(false, c1AfterForce.hasMore)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pagedRoomFeedShortListsAndEmptyFirstScreensSupportBoundedAutoAdvanceAndManualLoadMore() {
        fun room(id: String) = LiveRoom(Platform.TWITCH, id, title = "Stream $id", streamerName = id)

        // 1) Initial unfinished state (currentPage == 0): neither auto-append nor manual load-more is active
        val idle = PagedRoomFeedState()
        assertFalse(idle.hasCompletedInitialLoad)
        assertFalse(idle.canTriggerManualLoadMore)
        assertFalse(idle.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertFalse(idle.shouldAutoAppendForGrid(totalGridItems = 1, lastVisibleIndex = 0))
        assertFalse(idle.shouldShowManualLoadMoreAction)

        val initialLoading = PagedRoomFeedReducer.startRefresh(idle)!!.state
        assertFalse(initialLoading.hasCompletedInitialLoad)
        assertFalse(initialLoading.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertFalse(initialLoading.shouldShowManualLoadMoreAction)

        val initialFailed = PagedRoomFeedReducer.completeRefreshPage(
            state = initialLoading,
            token = initialLoading.activeRefreshToken,
            result = Result.failure(IOException("network down"))
        )
        assertFalse(initialFailed.hasCompletedInitialLoad)
        assertFalse(initialFailed.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertFalse(initialFailed.shouldShowManualLoadMoreAction)

        // 2) Short list threshold checks (1..5 items vs 6+ items)
        val rShort1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val short1State = PagedRoomFeedReducer.completeRefreshPage(
            state = rShort1.state,
            token = rShort1.token,
            result = Result.success(RoomPageResult(rooms = listOf(room("repeated")), hasMore = true))
        )
        assertTrue(short1State.hasCompletedInitialLoad)
        assertTrue("1-item short list rendered at index 0 MUST auto-append Page 2", short1State.shouldAutoAppendForGrid(totalGridItems = 1, lastVisibleIndex = 0))
        assertFalse("1-item short list before first layout pass must wait", short1State.shouldAutoAppendForGrid(totalGridItems = 1, lastVisibleIndex = -1))
        assertFalse("1-item short list with 0 laid-out grid items must wait", short1State.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertTrue("Short list (1..5 items) MUST expose manual load-more action", short1State.shouldShowManualLoadMoreAction)

        val rShort5 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val short5State = PagedRoomFeedReducer.completeRefreshPage(
            state = rShort5.state,
            token = rShort5.token,
            result = Result.success(RoomPageResult(rooms = (1..5).map { room("r$it") }, hasMore = true))
        )
        assertTrue("5-item list scrolled to last item (4) MUST auto-append", short5State.shouldAutoAppendForGrid(totalGridItems = 5, lastVisibleIndex = 4))
        assertFalse("5-item list not yet scrolled to bottom (index 2) must wait", short5State.shouldAutoAppendForGrid(totalGridItems = 5, lastVisibleIndex = 2))
        assertTrue("5-item short list MUST expose manual load-more action", short5State.shouldShowManualLoadMoreAction)

        val rNormal6 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val normal6State = PagedRoomFeedReducer.completeRefreshPage(
            state = rNormal6.state,
            token = rNormal6.token,
            result = Result.success(RoomPageResult(rooms = (1..6).map { room("r$it") }, hasMore = true))
        )
        assertFalse("6-item list at index 1 (< 6 - 4) must not auto-append yet", normal6State.shouldAutoAppendForGrid(totalGridItems = 6, lastVisibleIndex = 1))
        assertTrue("6-item list at index 2 (>= 6 - 4) MUST auto-append", normal6State.shouldAutoAppendForGrid(totalGridItems = 6, lastVisibleIndex = 2))
        assertFalse("Normal 6-item list with 0 empty appends does not force manual load-more button", normal6State.shouldShowManualLoadMoreAction)

        // 3) End-to-end short-list dedup-empty flow:
        //    Page 1: [repeated], hasMore=true -> auto-append triggers Page 2
        //    Page 2: [], hasMore=true -> shouldAutoAppendForGrid(1, 0) STILL true -> auto-append triggers Page 3
        //    Page 3: [unique_p3], hasMore=false -> rooms == [repeated, unique_p3], hasMore == false
        var flow = short1State
        assertTrue(flow.shouldAutoAppendForGrid(totalGridItems = 1, lastVisibleIndex = 0))
        val p2Start = PagedRoomFeedReducer.startAppend(flow, page = flow.nextAppendPage, expectedGeneration = flow.refreshGeneration)!!
        assertEquals(2, p2Start.page)
        assertFalse("While loading more, auto-append and manual action pause", p2Start.state.shouldAutoAppendForGrid(1, 0))
        assertFalse(p2Start.state.shouldShowManualLoadMoreAction)
        flow = PagedRoomFeedReducer.completeAppendPage(
            state = p2Start.state,
            generation = p2Start.generation,
            token = p2Start.token,
            page = p2Start.page,
            result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
        )
        assertEquals(2, flow.currentPage)
        assertEquals(1, flow.consecutiveEmptyAppends)
        assertTrue(flow.hasMore)
        assertTrue("After dedup-empty Page 2 on 1-item list, auto-append MUST still trigger Page 3", flow.shouldAutoAppendForGrid(totalGridItems = 1, lastVisibleIndex = 0))
        assertTrue(flow.shouldShowManualLoadMoreAction)

        val p3Start = PagedRoomFeedReducer.startAppend(flow, page = flow.nextAppendPage, expectedGeneration = flow.refreshGeneration)!!
        assertEquals(3, p3Start.page)
        flow = PagedRoomFeedReducer.completeAppendPage(
            state = p3Start.state,
            generation = p3Start.generation,
            token = p3Start.token,
            page = p3Start.page,
            result = Result.success(RoomPageResult(rooms = listOf(room("unique_p3")), hasMore = false))
        )
        assertEquals(listOf("repeated", "unique_p3"), flow.rooms.map { it.roomId })
        assertFalse(flow.hasMore)
        assertFalse(flow.shouldAutoAppendForGrid(totalGridItems = 2, lastVisibleIndex = 1))
        assertFalse(flow.shouldShowManualLoadMoreAction)

        // 4) Empty first screen (0 rooms on Page 1, hasMore = true):
        //    Bounded auto-advance up to MAX_AUTO_SKIP_EMPTY_PAGES, then pauses auto-append while keeping manual button!
        val rEmptyMore = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        var emptyFlow = PagedRoomFeedReducer.completeRefreshPage(
            state = rEmptyMore.state,
            token = rEmptyMore.token,
            result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
        )
        assertTrue(emptyFlow.hasCompletedInitialLoad)
        assertTrue(emptyFlow.rooms.isEmpty())
        assertTrue(emptyFlow.hasMore)
        assertEquals("Empty Page 1 with hasMore=true starts empty streak at 1", 1, emptyFlow.consecutiveEmptyAppends)
        assertTrue("Empty first screen with hasMore=true MUST auto-advance", emptyFlow.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertTrue("Empty first screen with hasMore=true MUST expose manual load-more action", emptyFlow.shouldShowManualLoadMoreAction)

        // Auto-advance empty Page 2 (streak=2) and empty Page 3 (streak=3 == MAX_AUTO_SKIP_EMPTY_PAGES)
        var autoSteps = 0
        while (emptyFlow.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1)) {
            val step = PagedRoomFeedReducer.startAppend(emptyFlow, page = emptyFlow.nextAppendPage, expectedGeneration = emptyFlow.refreshGeneration)!!
            emptyFlow = PagedRoomFeedReducer.completeAppendPage(
                state = step.state,
                generation = step.generation,
                token = step.token,
                page = step.page,
                result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = true))
            )
            autoSteps++
            assertTrue("Auto-advance on empty first screen must stay strictly bounded", autoSteps <= PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES)
        }
        assertEquals(PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES - 1, autoSteps)
        assertEquals(PagedRoomFeedReducer.MAX_AUTO_SKIP_EMPTY_PAGES, emptyFlow.consecutiveEmptyAppends)
        assertFalse("Once auto-skip cap is hit on empty screen, auto-append stops", emptyFlow.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertTrue("Once auto-skip cap is hit on empty screen, manual load-more button MUST remain available", emptyFlow.shouldShowManualLoadMoreAction)
        assertTrue(emptyFlow.needsManualLoadMore)

        // Manual click advances to Page 4 and recovers visible rooms
        val manualP4 = PagedRoomFeedReducer.startAppend(emptyFlow, page = emptyFlow.nextAppendPage, expectedGeneration = emptyFlow.refreshGeneration)!!
        assertEquals(4, manualP4.page)
        emptyFlow = PagedRoomFeedReducer.completeAppendPage(
            state = manualP4.state,
            generation = manualP4.generation,
            token = manualP4.token,
            page = manualP4.page,
            result = Result.success(RoomPageResult(rooms = listOf(room("recovered_p4")), hasMore = false))
        )
        assertEquals(listOf("recovered_p4"), emptyFlow.rooms.map { it.roomId })
        assertEquals(0, emptyFlow.consecutiveEmptyAppends)
        assertFalse(emptyFlow.hasMore)
        assertFalse(emptyFlow.shouldShowManualLoadMoreAction)

        // 5) Truly empty first screen (0 rooms, hasMore = false): terminal empty, zero auto/manual triggers
        val rEmptyEnd = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
        val emptyEnd = PagedRoomFeedReducer.completeRefreshPage(
            state = rEmptyEnd.state,
            token = rEmptyEnd.token,
            result = Result.success(RoomPageResult(rooms = emptyList(), hasMore = false))
        )
        assertTrue(emptyEnd.hasCompletedInitialLoad)
        assertEquals(0, emptyEnd.consecutiveEmptyAppends)
        assertFalse(emptyEnd.hasMore)
        assertFalse(emptyEnd.shouldAutoAppendForGrid(totalGridItems = 0, lastVisibleIndex = -1))
        assertFalse(emptyEnd.shouldShowManualLoadMoreAction)
    }
}
