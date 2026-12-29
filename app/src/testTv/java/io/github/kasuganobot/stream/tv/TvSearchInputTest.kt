package io.github.kasuganobot.stream.tv

import androidx.compose.foundation.text.input.TextFieldState
import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Test

class TvSearchInputTest {
    private fun paste(before: String, value: String, start: Int = 0, end: Int = before.length): String {
        val editor = TextFieldState(initialText = before)
        editor.edit {
            replace(start, end, value)
            with(tvSearchInput) { transformInput() }
        }
        return editor.text.toString()
    }

    @Test
    fun aLongRoomLinkReplacesThePreviouslySelectedRoom() {
        val link = "https://live.bilibili.com/12345?x=" + "a".repeat(140)
        val query = paste("99999", link)
        assertEquals(link.take(128), query)
        assertEquals(DirectRoomTarget(Platform.BILIBILI, "12345"), tvDirectTarget(query, Platform.HUYA))
    }

    @Test
    fun trimsOnlyTheNewTextAndKeepsAnExistingSuffix() {
        assertEquals("前" + "字".repeat(126) + "后", paste("前旧后", "字".repeat(200), 1, 2))
        assertEquals("b".repeat(128), paste("b".repeat(128), "a", 32, 32))
    }

    @Test
    fun remoteKeysKeepFullCharactersFromImeAndHistory() {
        val browser = TvBrowser(Platform.BILIBILI)
        browser.eraseSearchKey()
        assertEquals("", browser.query)
        browser.query = "主播🌙"
        browser.eraseSearchKey()
        browser.appendSearchKey('6')
        assertEquals("主播6", browser.query)
        val history = "x".repeat(127) + "🌙"
        browser.query = history
        browser.appendSearchKey('8')
        assertEquals(history, browser.query)
        browser.eraseSearchKey()
        browser.appendSearchKey('A')
        browser.appendSearchKey('9')
        assertEquals("x".repeat(127) + "A", browser.query)
    }

    @Test
    fun boundaryNeverSplitsASurrogatePair() {
        val prefix = "x".repeat(127)
        assertEquals(prefix, paste("", prefix + "🌙直播"))
        val exact = "x".repeat(126) + "🌙"
        assertEquals(exact, paste("", exact))
        assertEquals("房间 8", paste("", "房间 8"))
    }
}
