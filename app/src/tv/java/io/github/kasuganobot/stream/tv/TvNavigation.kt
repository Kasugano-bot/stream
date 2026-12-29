package io.github.kasuganobot.stream.tv

import io.github.kasuganobot.stream.core.model.DirectRoomTarget
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.core.model.matchesSameRoom

internal enum class TvTab(val title: String) {
    EXPLORE("发现"), FOLLOWS("关注"), HISTORY("历史"), SEARCH("搜索"), SETTINGS("设置")
}

/** Only explicit confirmation changes the selected platform or starts a network request. */
internal data class TvSource(
    val platform: Platform,
    val category: LiveCategory? = null,
    val keyword: String = "",
    val page: Int = 1
) {
    init {
        require(page > 0)
        require(category == null || (category.platform == platform && keyword.isEmpty()))
    }

    fun changePlatform(next: Platform) = TvSource(next, keyword = keyword)
}

internal fun tvDirectTarget(text: String, platform: Platform): DirectRoomTarget? {
    val input = text.trim()
    return RoomInputParser.parseUrlOrPrefixed(input) ?: if (RoomInputParser.isCandidateRoomId(input)) {
        DirectRoomTarget(platform, input)
    } else null
}

internal fun tvDigit(keyCode: Int): Int? = when (keyCode) {
    in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 ->
        keyCode - android.view.KeyEvent.KEYCODE_0
    in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 ->
        keyCode - android.view.KeyEvent.KEYCODE_NUMPAD_0
    else -> null
}

/** A page from a platform may span several screens. Never skip the partial last screen. */
internal class TvPage(
    val size: Int,
    val capacity: Int,
    first: Int,
    val sourcePage: Int,
    val hasNextPage: Boolean
) {
    init { require(size >= 0 && capacity > 0 && sourcePage > 0) }
    val start = first.coerceIn(0, (size - 1).coerceAtLeast(0)) / capacity * capacity
    val end = minOf(start + capacity, size)
    val canGoBack get() = start > 0 || sourcePage > 1
    val canAdvance get() = end < size || hasNextPage

    fun turn(step: Int): Pair<Int, Int>? = when {
        step == 1 && end < size -> sourcePage to end
        step == 1 && hasNextPage -> sourcePage + 1 to 0
        step == -1 && start > 0 -> sourcePage to (start - capacity)
        step == -1 && sourcePage > 1 -> sourcePage - 1 to Int.MAX_VALUE
        else -> null
    }
}

/** The channel list is a snapshot. A refresh, follow or history write must not reorder playback. */
internal data class TvChannels(val rooms: List<LiveRoom>, val index: Int) {
    val current get() = rooms[index]
    fun adjacent(step: Int): TvChannels? {
        if (step != -1 && step != 1) return null
        for (offset in 1 until rooms.size) {
            val next = (index + rooms.size + step * offset) % rooms.size
            val candidate = rooms[next]
            if (candidate.status != LiveStatus.OFFLINE && !candidate.matchesSameRoom(current)) {
                return copy(index = next)
            }
        }
        return null
    }
}
