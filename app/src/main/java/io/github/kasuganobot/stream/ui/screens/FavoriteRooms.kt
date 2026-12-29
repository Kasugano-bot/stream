package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.buildRoomIdentityIndex
import io.github.kasuganobot.stream.core.model.followKey

internal fun List<LiveRoom>.orderedFavorites(): List<LiveRoom> =
    sortedWith(
        compareByDescending<LiveRoom> { it.isPinned }
            .thenBy { it.status.ordinal }
            .thenByDescending { it.viewerCount }
    ).distinctBy { it.followKey }

// Preserve the saved key for group edits, including whitespace in older imports.
// Fall back to aliases if a refresh resolved a short room number while the sheet was open.
internal fun List<LiveRoom>.favoriteTarget(key: String): LiveRoom? =
    firstOrNull { it.followKey == key } ?: buildRoomIdentityIndex()[key]

internal fun LiveRoom.favoriteName(): String = streamerName.trim().ifBlank { title.trim().ifBlank { roomId } }

internal fun LiveRoom.favoriteSubtitle(): String {
    val topic = title.trim()
    return if (status == LiveStatus.OFFLINE || topic.isBlank() || topic.equals(favoriteName(), ignoreCase = true)) {
        platform.shortName
    } else {
        "${platform.shortName} · $topic"
    }
}

internal enum class FavoriteStatusFilter(val label: String, val status: LiveStatus?) {
    ALL("全部", null),
    LIVE("直播中", LiveStatus.LIVE),
    REPLAY("轮播", LiveStatus.REPLAY),
    OFFLINE("未开播", LiveStatus.OFFLINE);

    fun select(rooms: List<LiveRoom>): List<LiveRoom> =
        if (status == null) rooms else rooms.filter { it.status == status }

    // Omit redundant choices, but keep the way back when a refresh empties the selected filter.
    fun choices(rooms: List<LiveRoom>): List<Pair<FavoriteStatusFilter, Int>> {
        if (rooms.isEmpty()) return emptyList()
        val counts = rooms.groupingBy { it.status }.eachCount()
        if (this == ALL && counts.size == 1) return emptyList()
        return entries.mapNotNull { filter ->
            val count = filter.status?.let { counts[it] ?: 0 } ?: rooms.size
            if (count > 0 || filter == this) filter to count else null
        }
    }
}
