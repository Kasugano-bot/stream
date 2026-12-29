package io.github.kasuganobot.stream.ui.screens

import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.ui.screens.FavoriteStatusFilter.ALL
import io.github.kasuganobot.stream.ui.screens.FavoriteStatusFilter.LIVE
import io.github.kasuganobot.stream.ui.screens.FavoriteStatusFilter.OFFLINE
import io.github.kasuganobot.stream.ui.screens.FavoriteStatusFilter.REPLAY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteRoomsTest {
    private val live = LiveRoom(Platform.HUYA, "A", title = "下午场", streamerName = "阿甲", viewerCount = 21)
    private val offline = live.copy(roomId = "b", status = LiveStatus.OFFLINE)
    private val replay = live.copy(roomId = "c", status = LiveStatus.REPLAY)

    @Test
    fun statusCountsUseTheSameUniqueOrderedRoomsAsBothLayouts() {
        val pinned = offline.copy(isPinned = true)
        val other = live.copy(platform = Platform.DOUYU, viewerCount = 55)
        val rooms = listOf(replay, offline, live, pinned, live.copy(roomId = "a"), other).orderedFavorites()
        assertEquals(listOf(pinned, other, live, replay), rooms)
        assertEquals(listOf(ALL to 4, LIVE to 2, REPLAY to 1, OFFLINE to 1), ALL.choices(rooms))
        assertEquals(listOf(other, live), LIVE.select(rooms))
        assertEquals(listOf(replay), REPLAY.select(rooms))
        assertEquals(listOf(pinned), OFFLINE.select(rooms))
    }

    @Test
    fun actionsKeepImportedRoomKeysAndSurviveCanonicalRoomRefresh() {
        val imported = live.copy(roomId = " A ")
        val canonical = live.copy(roomId = "123", realRoomId = "A")
        val rooms = listOf(canonical, imported)
        assertEquals(imported, rooms.favoriteTarget(imported.followKey))
        assertEquals(canonical, listOf(canonical).favoriteTarget(live.followKey))
        assertEquals(imported, rooms.favoriteTarget(live.followKey))
        assertEquals(live, (rooms + live).favoriteTarget(live.followKey))
        assertEquals(null, rooms.favoriteTarget(offline.followKey))
    }

    @Test
    fun editingDuringARefreshRetainsOnlySurvivingMembersWithoutResettingTheDraft() {
        val merged = live.copy(roomId = "123", realRoomId = "456")
        val other = live.copy(platform = Platform.DOUYU, roomId = "456")
        val rooms = listOf(merged, other, offline)
        val oldKey = live.copy(roomId = "456").followKey
        val draft = setOf(oldKey, merged.followKey, offline.followKey, "huya:gone")
        val expected = setOf(merged.followKey, offline.followKey)
        assertEquals(expected, FollowGroups.resolveMembers(FollowGroups.memberIndex(rooms), draft))
        val group = FollowGroup("a", "常看", setOf(merged.followKey, other.followKey))
        val updated = FollowGroups.applyEdit(
            listOf(group), rooms, FollowGroupEdit.Save(group.id, group.name, draft)
        )
        assertEquals(expected, updated.single().roomKeys)
        val removed = FollowGroups.applyEdit(updated, rooms, FollowGroupEdit.Assign(oldKey, emptySet()))
        assertEquals(setOf(offline.followKey), removed.single().roomKeys)
        val added = FollowGroups.applyEdit(removed, rooms, FollowGroupEdit.Assign(oldKey, setOf(group.id)))
        assertEquals(expected, added.single().roomKeys)
    }

    @Test(expected = IllegalArgumentException::class)
    fun removedCreatorCannotBeReassignedByAnOutdatedQuickAction() {
        FollowGroups.applyEdit(
            listOf(FollowGroup("a", "常看")), listOf(offline.copy(realRoomId = "b")),
            FollowGroupEdit.Assign(live.followKey, setOf("a"))
        )
    }

    @Test
    fun oneCheckboxCannotOverwriteOtherGroupsAddedByAnAliasMerge() {
        val merged = live.copy(roomId = "123", realRoomId = "456")
        val rooms = listOf(merged)
        val previousKey = "huya: 456 "
        val groups = listOf(
            FollowGroup("a", "游戏", setOf(merged.followKey)),
            FollowGroup("b", "常看", setOf(merged.followKey)),
            FollowGroup("c", "晚间")
        )
        assertEquals(merged, rooms.favoriteTarget(previousKey))
        assertEquals(setOf(merged.followKey), FollowGroups.resolveMembers(FollowGroups.memberIndex(rooms), listOf(previousKey)))
        val added = FollowGroups.applyEdit(groups, rooms, FollowGroupEdit.SetMembership(previousKey, "c", true))
        assertTrue(added.all { it.roomKeys == setOf(merged.followKey) })
        val removed = FollowGroups.applyEdit(added, rooms, FollowGroupEdit.SetMembership(previousKey, "c", false))
        assertEquals(groups, removed)
    }

    @Test
    fun emptyAndSingleStatusViewsHaveNoRedundantFilters() {
        assertTrue(ALL.choices(emptyList()).isEmpty())
        assertTrue(LIVE.choices(emptyList()).isEmpty())
        assertTrue(ALL.choices(listOf(live, live.copy(roomId = "2"))).isEmpty())
        assertTrue(ALL.choices(listOf(offline)).isEmpty())
        assertEquals(listOf(ALL to 2, LIVE to 1, OFFLINE to 1), ALL.choices(listOf(offline, live)))
    }

    @Test
    fun lastStreamGoingOfflineKeepsAnEscapeFromTheSelectedFilter() {
        val updated = listOf(offline, live.copy(status = LiveStatus.OFFLINE))
        assertTrue(LIVE.select(updated).isEmpty())
        assertEquals(listOf(ALL to 2, LIVE to 0, OFFLINE to 2), LIVE.choices(updated))
        assertEquals(updated, ALL.select(updated))
    }

    @Test
    fun groupFiltersDoNotCountOrRevealUnrelatedFollows() {
        val rooms = listOf(offline, live, replay).orderedFavorites()
        val groups = listOf(
            FollowGroup("a", "日常", setOf(live.followKey, offline.followKey)),
            FollowGroup("b", "常看", setOf(live.followKey))
        )
        val grouped = FollowGroups.select(rooms, groups, "a")
        assertEquals(listOf(ALL to 2, LIVE to 1, OFFLINE to 1), ALL.choices(grouped))
        assertEquals(listOf(offline), OFFLINE.select(grouped))
        assertEquals(listOf(replay), FollowGroups.select(rooms, groups, FollowGroups.UNGROUPED))
        assertEquals(rooms, FollowGroups.select(rooms, groups, "removed"))
    }

    @Test
    fun conciseCaptionsOmitRepeatedOrStaleTitlesAndNeverLoseIdentity() {
        assertEquals("阿甲", live.favoriteName())
        assertEquals("虎牙 · 下午场", live.favoriteSubtitle())
        assertEquals("虎牙", offline.favoriteSubtitle())
        assertEquals("虎牙", live.copy(title = " 阿甲 ").favoriteSubtitle())
        val unnamed = live.copy(streamerName = " ")
        assertEquals("下午场", unnamed.favoriteName())
        assertEquals("虎牙", unnamed.favoriteSubtitle())
        assertEquals("A", unnamed.copy(title = "").favoriteName())
    }
}
