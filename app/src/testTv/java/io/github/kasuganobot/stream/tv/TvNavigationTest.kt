package io.github.kasuganobot.stream.tv

import android.view.KeyEvent
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.RoomPageResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvNavigationTest {
    private val category = LiveCategory(Platform.HUYA, "10", "2", "测试")
    private val room = LiveRoom(Platform.BILIBILI, "1", "100", title = "房间", streamerName = "主播")

    @Test fun tvAndPhoneHaveDistinctPackageNames() {
        assertTrue(BuildConfig.IS_TV)
        assertEquals("io.github.kasuganobot.stream.tv", BuildConfig.APPLICATION_ID)
    }

    @Test fun dialogDensityFitsTheUsableWindowAfterSystemInsets() {
        // 960×540 at 240 dpi has 504 usable pixels below the dialog's status bar.
        val dialog = tvWindowDensity(960, 504, 1.3f)
        assertEquals(504f / 540, dialog.density, 0.0001f)
        assertEquals(1.15f, dialog.fontScale, 0.0001f)
        assertEquals(1f, tvWindowDensity(960, 540, 1f).density, 0.0001f)
        assertEquals(640f / 760, tvWindowDensity(640, 480, 1f).density, 0.0001f)
        assertEquals(4f, tvWindowDensity(3840, 2160, 1f).density, 0.0001f)
    }

    @Test fun aLinkOrPrefixOverridesOnlyTheChosenPlatform() {
        assertEquals(DirectRoomTarget(Platform.TWITCH, "abc_123"), tvDirectTarget(" abc_123 ", Platform.TWITCH))
        assertEquals(DirectRoomTarget(Platform.HUYA, "1234"), tvDirectTarget("虎牙:1234", Platform.KICK))
        assertEquals(DirectRoomTarget(Platform.BILIBILI, "6"), tvDirectTarget("https://live.bilibili.com/6", Platform.HUYA))
        assertNull(tvDirectTarget("   ", Platform.HUYA))
        assertNull(tvDirectTarget("不能作为房间号", Platform.HUYA))
    }

    @Test fun digitsSupportRemotesAndUsbKeypadsButNeverStealSystemKeys() {
        for (digit in 0..9) {
            assertEquals(digit, tvDigit(KeyEvent.KEYCODE_0 + digit))
            assertEquals(digit, tvDigit(KeyEvent.KEYCODE_NUMPAD_0 + digit))
        }
        for (code in listOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME)) {
            assertNull(tvDigit(code))
        }
    }

    @Test fun channelKeysFollowOriginalOrderAndSkipOfflineOrDuplicateAliases() {
        val alias = room.copy(roomId = "100")
        val offline = room.copy(roomId = "2", realRoomId = "2", status = LiveStatus.OFFLINE)
        val other = room.copy(platform = Platform.HUYA, roomId = "1")
        val queue = TvChannels(listOf(room, alias, offline, other), 0)
        assertEquals(other, queue.adjacent(1)?.current)
        assertEquals(other, queue.adjacent(-1)?.current)
        assertEquals(room, queue.adjacent(1)?.adjacent(1)?.current)
        assertNull(TvChannels(listOf(room, alias, offline), 0).adjacent(1))
        assertNull(TvChannels(listOf(room), 0).adjacent(-1))
    }

    @Test fun constrainedAndWideLayoutsCanTraverseEveryRoomInBothDirections() {
        for (size in 1..110) for (capacity in listOf(6, 8)) {
            val seen = mutableListOf<Int>()
            var page = TvPage(size, capacity, 0, 1, false)
            assertFalse(page.canGoBack)
            while (true) {
                seen.addAll(page.start until page.end)
                val (_, first) = page.turn(1) ?: break
                page = TvPage(size, capacity, first, 1, false)
            }
            assertEquals((0 until size).toList(), seen)
            assertFalse(page.canAdvance)
            while (page.canGoBack) {
                val (_, first) = requireNotNull(page.turn(-1))
                page = TvPage(size, capacity, first, 1, false)
            }
            assertEquals(0, page.start)
        }
    }

    @Test fun remotePagingIsReversibleEvenAfterEmptyOrPartialPages() {
        val before = TvPage(19, 8, 16, 1, true)
        assertEquals(2 to 0, before.turn(1))
        val empty = TvPage(0, 8, 0, 2, true)
        assertEquals(3 to 0, empty.turn(1))
        val (number, last) = requireNotNull(empty.turn(-1))
        assertEquals(before.start, TvPage(19, 8, last, number, true).start)
        assertEquals(0, TvPage(1, 8, 16, 1, false).start)
    }

    @Test fun changingPlatformDropsAnInvalidCategoryButKeepsTheSubmittedSearch() {
        val grouped = TvSource(Platform.HUYA, category, page = 3)
        assertEquals(TvSource(Platform.KICK), grouped.changePlatform(Platform.KICK))
        val searched = TvSource(Platform.HUYA, keyword = "live", page = 4)
        assertEquals(TvSource(Platform.KICK, keyword = "live"), searched.changePlatform(Platform.KICK))
    }

    @Test fun staleResponsesCannotReplaceANewerSelectionOrAForceRefresh() {
        val browser = TvBrowser(Platform.BILIBILI)
        val original = browser.request
        browser.setSource(TvSource(Platform.HUYA))
        val next = browser.request
        val oldPage = Result.success(RoomPageResult(listOf(room), false))
        browser.acceptPage(original, oldPage)
        assertNull(browser.page)
        browser.setSource(TvSource(Platform.HUYA), refresh = true)
        browser.acceptPage(next, oldPage)
        assertTrue(browser.forceRefresh)
        assertNull(browser.page)
        browser.acceptPage(browser.request, Result.failure(IllegalStateException("offline")))
        assertTrue(browser.failed)
        assertFalse(browser.forceRefresh)
        assertTrue(browser.page!!.rooms.isEmpty())
        browser.setSource(TvSource(Platform.BILIBILI))
        browser.acceptPage(browser.request, oldPage)
        assertFalse(browser.failed)
        assertEquals(room, browser.page!!.rooms.single())
    }

    @Test fun backExitsOneLayerAtATimeAndRestoresFocus() {
        var finished = false
        val browser = TvBrowser(Platform.HUYA)
        fun back() = browser.back { finished = true }
        browser.choosingCategory = true
        back()
        assertFalse(browser.choosingCategory)
        assertEquals("categories", browser.focus.pending)
        browser.setSource(TvSource(Platform.HUYA, category))
        back()
        assertNull(browser.source.category)
        browser.select(TvTab.SEARCH)
        browser.query = "123"
        browser.setSource(TvSource(Platform.HUYA, keyword = browser.query))
        back()
        assertTrue(browser.searchInput)
        assertEquals("123", browser.query)
        back()
        assertEquals(TvTab.EXPLORE, browser.tab)
        assertFalse(finished)
        back()
        assertTrue(finished)
    }

    @Test fun slowPreferenceReadCanChangeStartupPlatformOnlyBeforeNavigation() {
        val cold = TvBrowser(Platform.BILIBILI)
        cold.applyStartupPlatform(Platform.HUYA)
        assertEquals(Platform.HUYA, cold.source.platform)
        assertEquals(Platform.HUYA.id, cold.focus.pending)
        val navigated = TvBrowser(Platform.BILIBILI)
        navigated.interacted = true
        navigated.applyStartupPlatform(Platform.HUYA)
        assertEquals(Platform.BILIBILI, navigated.source.platform)
        val selected = TvBrowser(Platform.BILIBILI)
        selected.setSource(TvSource(Platform.KICK))
        selected.applyStartupPlatform(Platform.HUYA)
        assertEquals(Platform.KICK, selected.source.platform)
    }

    @Test fun followsRefreshRestoresTheSameRoomEvenAcrossPagesWithoutStealingHeaderFocus() {
        val before = (1..10).map { room.copy(roomId = it.toString(), realRoomId = it.toString()) }
        val after = before.reversed()
        val browser = TvBrowser(Platform.BILIBILI)
        browser.select(TvTab.FOLLOWS)
        browser.focus.pending = null
        browser.reconcileFollows(before, after)
        assertNull(browser.restoreRoom)
        assertNull(browser.focus.pending)
        browser.focus.roomKey = before.first().uniqueKey
        browser.reconcileFollows(before, after)
        assertEquals(before.first().uniqueKey, browser.restoreRoom)
        assertEquals("room", browser.focus.pending)
        val index = after.indexOfFirst { it.uniqueKey == browser.restoreRoom }
        assertEquals(8, TvPage(after.size, 8, index, 1, false).start)
    }
}
