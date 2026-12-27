package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.screens.ChatAutoScrollLogic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionTest {
    private val channel = LiveRoom(Platform.DOUYIN, "123", title = "A", streamerName = "B",
        realRoomId = "1234567890000000001")

    @Test
    fun hiddenPanelRetainsOnlyTheNewestMessagesAndPublishesOnceOnReturn() = runTest {
        val history = ChatHistory()
        val message = DanmakuMessage(1, Platform.HUYA, "name", "text")
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { history.observePanel() }
        for (i in 1L..1_000L) {
            assertFalse(history.append(message.copy(id = i)))
            history.publish()
        }
        assertTrue(history.messages.value.isEmpty())
        val first = launch(start = CoroutineStart.UNDISPATCHED) { history.messages.collect {} }
        yield()
        assertEquals((801L..1_000L).toList(), history.messages.value.map { it.id })
        assertTrue(history.append(message.copy(id = 1_001)))
        history.publish()
        first.cancelAndJoin()
        yield()
        assertTrue(history.messages.value.isEmpty())
        for (i in 1_002L..1_201L) assertFalse(history.append(message.copy(id = i)))
        history.publish()
        assertTrue(history.messages.value.isEmpty())
        history.removeBlocked { it.id % 2L == 0L }
        assertTrue(history.messages.value.isEmpty())
        assertFalse(history.append(message.copy(id = 1_203)))
        val second = launch(start = CoroutineStart.UNDISPATCHED) { history.messages.collect {} }
        yield()
        assertEquals((1_003L..1_203L step 2).toList(), history.messages.value.map { it.id })
        history.clear()
        assertTrue(history.messages.value.isEmpty())
        second.cancelAndJoin()
    }

    @Test
    fun broadcastIdentityCanChangeWithoutChangingTheVideoTarget() {
        assertTrue(chatTargetChanged(channel, channel.copy(realRoomId = "1234567890000000002")))
        assertFalse(chatTargetChanged(channel, channel.copy(realRoomId = "123")))
        assertFalse(chatTargetChanged(channel, channel.copy(title = "new title")))
        for ((platform, id) in listOf(Platform.KUAISHOU to "liveStreamId", Platform.KICK to "chatroomId",
            Platform.HUYA to "lChannelId", Platform.HUYA to "lSubChannelId")) {
            val old = channel.copy(platform = platform, extraData = mapOf(id to "123"))
            assertTrue(chatTargetChanged(old, old.copy(extraData = mapOf(id to "456"))))
            assertFalse(chatTargetChanged(old, old.copy(extraData = mapOf(id to ""))))
            assertFalse(chatTargetChanged(old, old.copy(extraData = old.extraData + ("wsToken" to "new"))))
        }
    }

    @Test
    fun filteringTheLastRowDoesNotInventUnreadMessagesAfterAReconnect() {
        val sequence = ChatSequence()
        val upstream = DanmakuMessage(1, Platform.DOUYU, "name", "text")
        val initial = List(3) { sequence.append(upstream) }
        val lastRead = initial.last().id
        val filtered = initial.dropLast(1)
        assertEquals(0, ChatAutoScrollLogic.countAfter(filtered, lastRead))
        val reconnected = filtered + sequence.append(upstream)
        assertEquals(listOf(1L, 2L, 4L), reconnected.map { it.id })
        assertEquals(1, ChatAutoScrollLogic.countAfter(reconnected, lastRead))
        val truncated = List(200) { sequence.append(upstream) }
        assertEquals(200, ChatAutoScrollLogic.countAfter(truncated, lastRead))
        assertEquals(0, ChatAutoScrollLogic.countAfter(truncated, null))
    }
}
