package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.screens.ChatAutoScrollLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionTest {
    private val channel = LiveRoom(Platform.DOUYIN, "123", title = "A", streamerName = "B",
        realRoomId = "1234567890000000001")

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
