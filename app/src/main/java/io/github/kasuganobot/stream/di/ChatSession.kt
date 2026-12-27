package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.platform.douyin.DouyinDanmakuClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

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

/**
 * Main dispatcher only. Retain recent messages across fullscreen and reconnects,
 * but do not build lists or wake the batching coroutine when the panel is absent.
 */
internal class ChatHistory {
    private val recent = ArrayDeque<DanmakuMessage>(CAPACITY)
    private val snapshots = MutableStateFlow<List<DanmakuMessage>>(emptyList())
    val messages = snapshots.asStateFlow()
    private var dirty = false

    suspend fun observePanel() {
        snapshots.subscriptionCount.map { it > 0 }.distinctUntilChanged().collect { visible ->
            if (visible) {
                publish()
            } else if (snapshots.subscriptionCount.value == 0) {
                // A hidden panel must not retain or briefly redisplay an older window.
                snapshots.value = emptyList()
                dirty = recent.isNotEmpty()
            }
        }
    }

    fun append(message: DanmakuMessage): Boolean {
        if (recent.size == CAPACITY) recent.removeFirst()
        recent.addLast(message)
        dirty = true
        return snapshots.subscriptionCount.value > 0
    }

    fun publish() {
        if (dirty && snapshots.subscriptionCount.value > 0) {
            dirty = false
            snapshots.value = recent.toList()
        }
    }

    fun removeBlocked(blocks: (DanmakuMessage) -> Boolean) {
        if (recent.removeAll(blocks) || snapshots.value.any(blocks)) {
            // Never flash a now-blocked name from an older snapshot on re-entry.
            dirty = true
            if (snapshots.subscriptionCount.value == 0) snapshots.value = emptyList()
            else publish()
        }
    }

    fun clear() {
        dirty = false
        recent.clear()
        snapshots.value = emptyList()
    }

    private companion object {
        const val CAPACITY = 200
    }
}
