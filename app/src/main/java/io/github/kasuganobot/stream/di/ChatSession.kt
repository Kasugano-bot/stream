package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.platform.douyin.DouyinDanmakuClient

/** A stable channel or web ID can host a different broadcast than the cached preview. */
internal fun chatTargetChanged(previous: LiveRoom, current: LiveRoom): Boolean {
    fun changed(key: String): Boolean {
        val before = previous.extraData[key]?.trim().orEmpty()
        val after = current.extraData[key]?.trim().orEmpty()
        return after.isNotEmpty() && after != "0" && before != after
    }
    return when (current.platform) {
        Platform.DOUYIN -> {
            val latest = current.realRoomId.trim()
            DouyinDanmakuClient.isValid19DigitRoomId(latest) && latest != previous.realRoomId.trim()
        }
        Platform.KUAISHOU -> changed("liveStreamId")
        Platform.HUYA -> changed("lChannelId") || changed("lSubChannelId") || changed("lYyid")
        Platform.KICK -> changed("chatroomId") || changed("livestreamId")
        else -> false
    }
}

/** Main-thread list identity, independent of upstream IDs that restart after reconnect. */
internal class ChatSequence {
    private var next = 0L
    fun append(message: DanmakuMessage): DanmakuMessage {
        val id = ++next
        return if (message.id == id) message else message.copy(id = id)
    }
}
