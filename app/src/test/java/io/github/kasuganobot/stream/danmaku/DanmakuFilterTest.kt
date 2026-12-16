package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.MutedNickname
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuFilterTest {
    private val message = DanmakuMessage(12, Platform.HUYA, "Alice", "🎶 Today 的歌很好听")

    @Test
    fun keywordsMatchLiteralSubstringsAcrossAllMessageTypes() {
        val rules = DanmakuFilters(keywords = listOf(" day ", "DaY", "上车", ".*")).normalized()
        assertEquals(listOf("day", "上车", ".*"), rules.keywords)
        val filter = DanmakuFilter(rules, Platform.HUYA)
        for (type in DanmakuType.entries) assertTrue(filter.blocks(message.copy(type = type)))
        assertTrue(filter.blocks(message.copy(content = "快上车啦")))
        assertFalse(filter.blocks(message.copy(content = "🎶今天")))
        assertTrue(filter.blocks(message.copy(content = "abc.*xyz")))
    }

    @Test
    fun nicknameRequiresExactNameAndMatchingPlatformOrAll() {
        val rules = DanmakuFilters(nicknames = listOf(
            MutedNickname(" alice ", Platform.HUYA), MutedNickname("ALICE", Platform.HUYA),
            MutedNickname("Alice", Platform.DOUYU), MutedNickname("Everyone")
        )).normalized()
        assertEquals(3, rules.nicknames.size)
        val filter = DanmakuFilter(rules, Platform.HUYA)
        assertTrue(filter.blocks(message))
        assertFalse(filter.blocks(message.copy(userName = "Alice123", content = "Alice")))
        val other = DanmakuFilter(rules, Platform.KICK)
        assertFalse(other.blocks(message.copy(platform = Platform.KICK)))
        assertTrue(other.blocks(message.copy(platform = Platform.KICK, userName = "EVERYONE")))
    }

    @Test
    fun systemAndSuperChatAreIndependentAndMasterSwitchPreservesRules() {
        val system = DanmakuFilters(hideSystem = true)
        val paid = DanmakuFilters(hideSuperChat = true)
        val paidMessage = message.copy(type = DanmakuType.SUPER_CHAT)
        val notice = message.copy(type = DanmakuType.SYSTEM)
        assertFalse(DanmakuFilter(system, Platform.HUYA).blocks(paidMessage))
        assertTrue(DanmakuFilter(system, Platform.HUYA).blocks(notice))
        assertTrue(DanmakuFilter(paid, Platform.HUYA).blocks(paidMessage))
        assertFalse(DanmakuFilter(paid, Platform.HUYA).blocks(notice))
        val paused = DanmakuFilter(system.copy(enabled = false, hideSuperChat = true, keywords = listOf("歌")), Platform.HUYA)
        for (type in DanmakuType.entries) {
            assertFalse(paused.blocks(message.copy(type = type)))
            assertFalse(DanmakuFilter(DanmakuFilters(), Platform.HUYA).blocks(message.copy(type = type)))
        }
    }

    @Test
    fun rejectUnboundedOrInvalidRules() {
        for (bad in listOf("   ", "word\nword", "a\u0000b", "a".repeat(65))) {
            assertTrue(runCatching { DanmakuFilters(keywords = listOf(bad)).normalized() }.isFailure)
            assertTrue(runCatching { DanmakuFilters(nicknames = listOf(MutedNickname(bad))).normalized() }.isFailure)
        }
        val limit = List(100) { "key$it" }
        assertEquals(100, DanmakuFilters(keywords = limit).normalized().keywords.size)
        assertTrue(runCatching { DanmakuFilters(keywords = limit + "more").normalized() }.isFailure)
        assertTrue(runCatching {
            DanmakuFilters(nicknames = (limit + "more").map { MutedNickname(it) }).normalized()
        }.isFailure)
    }
}
