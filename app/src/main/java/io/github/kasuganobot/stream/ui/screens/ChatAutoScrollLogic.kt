package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.DanmakuMessage

/**
 * Pure, unit-testable state helper for portrait / 2-pane live chat auto-scrolling and
 * floating "回到底部" button visibility.
 */
internal object ChatAutoScrollLogic {
    const val NEAR_BOTTOM_THRESHOLD_ITEMS = 3
    const val FAST_PREJUMP_DISTANCE_THRESHOLD = 24
    const val FAST_PREJUMP_TAIL_OFFSET = 10

    fun countAfter(messages: List<DanmakuMessage>, lastRead: Long?): Int {
        if (lastRead == null) return 0
        val previous = messages.indexOfLast { it.id <= lastRead }
        return messages.lastIndex - previous
    }

    fun isNearBottom(
        lastVisibleIndex: Int,
        totalItemsCount: Int,
        thresholdItems: Int = NEAR_BOTTOM_THRESHOLD_ITEMS
    ): Boolean {
        if (totalItemsCount <= 1) return true
        return lastVisibleIndex >= totalItemsCount - thresholdItems.coerceAtLeast(1)
    }

    /**
     * Determines updated `isPinnedToBottom` without ever unpinning during programmatic
     * scroll-to-bottom animations or burst message arrivals.
     */
    fun computeNextPinState(
        currentlyPinned: Boolean,
        isNearBottom: Boolean,
        isUserDragging: Boolean,
        hasActiveUserScrollGesture: Boolean,
        isProgrammaticScrollToBottom: Boolean
    ): Boolean {
        if (isProgrammaticScrollToBottom) return true
        if (isNearBottom && !isUserDragging) return true
        if (!isNearBottom && (isUserDragging || hasActiveUserScrollGesture)) return false
        return currentlyPinned
    }

    fun shouldShowScrollToBottomPill(
        messageCount: Int,
        isPinnedToBottom: Boolean,
        unreadCount: Int
    ): Boolean {
        return messageCount > 0 && (!isPinnedToBottom || unreadCount > 0)
    }

    fun formatScrollToBottomPillLabel(unreadCount: Int): String {
        return if (unreadCount > 0) {
            "$unreadCount 条新弹幕 · 回到底部"
        } else {
            "回到底部 · 自动滚动"
        }
    }

    fun computePreJumpIndex(targetLastIndex: Int, currentLastVisibleIndex: Int): Int? {
        if (targetLastIndex <= 0) return null
        val distance = targetLastIndex - currentLastVisibleIndex.coerceAtLeast(0)
        return if (distance > FAST_PREJUMP_DISTANCE_THRESHOLD) {
            (targetLastIndex - FAST_PREJUMP_TAIL_OFFSET).coerceAtLeast(0)
        } else {
            null
        }
    }
}
