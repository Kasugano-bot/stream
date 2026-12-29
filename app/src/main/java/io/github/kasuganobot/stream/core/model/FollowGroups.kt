package io.github.kasuganobot.stream.core.model

import java.util.Locale
import java.util.PriorityQueue
import java.util.UUID
import kotlinx.serialization.Serializable

/** Membership is local and independent of server-provided room metadata. */
@Serializable
data class FollowGroup(
    val id: String,
    val name: String,
    val roomKeys: Set<String> = emptySet()
)

val LiveRoom.followKey: String get() = uniqueKey.lowercase(Locale.ROOT)

sealed interface FollowGroupEdit {
    data class Save(val id: String?, val name: String, val roomKeys: Set<String>) : FollowGroupEdit
    data class Delete(val id: String) : FollowGroupEdit
    data class Assign(val roomKey: String, val groupIds: Set<String>) : FollowGroupEdit
    data class SetMembership(val roomKey: String, val groupId: String, val included: Boolean) : FollowGroupEdit
}

object FollowGroups {
    const val MAX_GROUPS = 32
    const val MAX_NAME_LENGTH = 24
    const val UNGROUPED = "ungrouped"

    fun nameError(name: String, groups: List<FollowGroup>, currentId: String?): String? {
        val value = name.trim()
        return when {
            value.isEmpty() -> "请输入分组名称"
            value.length > MAX_NAME_LENGTH -> "分组名称最多 $MAX_NAME_LENGTH 个字符"
            value.any { it.isISOControl() } -> "分组名称不能包含换行或控制字符"
            value in setOf("全部", "全部关注", "未分组") -> "请换一个分组名称"
            groups.any { it.id != currentId && it.name.equals(value, ignoreCase = true) } -> "已有同名分组"
            currentId == null && groups.size >= MAX_GROUPS -> "最多创建 $MAX_GROUPS 个分组"
            else -> null
        }
    }

    // A refresh may merge two room IDs while the editor is open or awaiting the write lock.
    // Match persisted keys exactly first, then resolve surviving aliases within the same platform.
    internal fun memberIndex(rooms: List<LiveRoom>): Map<String, LiveRoom> =
        rooms.associateByTo(rooms.buildRoomIdentityIndex().toMutableMap()) { it.followKey }

    internal fun resolveRoom(index: Map<String, LiveRoom>, key: String): LiveRoom? {
        index[key]?.let { return it }
        // Legacy imports can include whitespace that a later alias merge normalizes.
        val split = key.indexOf(':')
        if (split < 1) return null
        return index[key.take(split + 1) + key.substring(split + 1).trim()]
    }

    internal fun resolveMembers(index: Map<String, LiveRoom>, keys: Collection<String>): Set<String> =
        keys.mapNotNullTo(linkedSetOf()) { resolveRoom(index, it)?.followKey }

    private fun FollowGroup.withMember(key: String, included: Boolean): FollowGroup = when {
        included == (key in roomKeys) -> this
        included -> copy(roomKeys = roomKeys + key)
        else -> copy(roomKeys = roomKeys - key)
    }

    fun applyEdit(
        groups: List<FollowGroup>,
        rooms: List<LiveRoom>,
        edit: FollowGroupEdit
    ): List<FollowGroup> = when (edit) {
        is FollowGroupEdit.Save -> {
            val error = nameError(edit.name, groups, edit.id)
            require(error == null) { error.orEmpty() }
            require(edit.id == null || groups.any { it.id == edit.id }) { "分组已删除" }
            val members = resolveMembers(memberIndex(rooms), edit.roomKeys)
            val updated = FollowGroup(edit.id ?: UUID.randomUUID().toString(), edit.name.trim(), members)
            if (edit.id == null) groups + updated else groups.map { if (it.id == edit.id) updated else it }
        }
        is FollowGroupEdit.Delete -> groups.filterNot { it.id == edit.id }
        is FollowGroupEdit.Assign -> {
            val key = requireNotNull(resolveRoom(memberIndex(rooms), edit.roomKey)) { "主播已取消关注" }.followKey
            groups.map { it.withMember(key, it.id in edit.groupIds) }
        }
        is FollowGroupEdit.SetMembership -> {
            // A checkbox only changes its own group. A concurrent refresh may have merged
            // aliases and added memberships that were not visible when the sheet opened.
            val key = requireNotNull(resolveRoom(memberIndex(rooms), edit.roomKey)) { "主播已取消关注" }.followKey
            require(groups.any { it.id == edit.groupId }) { "分组已删除" }
            groups.map { if (it.id == edit.groupId) it.withMember(key, edit.included) else it }
        }
    }

    private data class DirectMatch(
        val tier: Int,
        val target: String
    ) : Comparable<DirectMatch> {
        override fun compareTo(other: DirectMatch): Int {
            if (tier != other.tier) return tier.compareTo(other.tier)
            return target.compareTo(other.target)
        }
    }

    private class RouteState(
        val hops: Int,
        val roleCost: Int,
        val directTier: Int,
        val target: String
    ) : Comparable<RouteState> {
        override fun compareTo(other: RouteState): Int {
            if (hops != other.hops) return hops.compareTo(other.hops)
            if (roleCost != other.roleCost) return roleCost.compareTo(other.roleCost)
            if (directTier != other.directTier) return directTier.compareTo(other.directTier)
            return target.compareTo(other.target)
        }
    }

    private class QueueNode(
        val state: RouteState,
        val isRoom: Boolean,
        val id: Int
    ) : Comparable<QueueNode> {
        override fun compareTo(other: QueueNode): Int {
            val cmp = state.compareTo(other.state)
            if (cmp != 0) return cmp
            if (isRoom != other.isRoom) return if (!isRoom) -1 else 1
            return id.compareTo(other.id)
        }
    }

    /**
     * Classifies every canonical identity key on [room] by its minimum role rank:
     * 0 = primary `followKey` / trimmed `roomId`, 1 = meaningful `realRoomId`,
     * 2 = secondary alias (`short_id`, `requestedRoomId`, `room_aliases`).
     */
    private fun classifyRoomKeys(room: LiveRoom): LinkedHashMap<String, Int> {
        val ranked = LinkedHashMap<String, Int>(8)
        val prefix = "${room.platform.id}:"
        val followKey = room.followKey
        ranked[followKey] = 0
        val trimmedPrimary = room.roomId.trim()
        if (trimmedPrimary.isNotEmpty()) {
            ranked["$prefix$trimmedPrimary".lowercase(Locale.ROOT)] = 0
        }
        if (isMeaningfulRoomAlias(room.realRoomId)) {
            val realKey = "$prefix${room.realRoomId.trim()}".lowercase(Locale.ROOT)
            if (realKey !in ranked) ranked[realKey] = 1
        }
        for (aliasKey in room.identityKeys()) {
            if (aliasKey !in ranked) ranked[aliasKey] = 2
        }
        return ranked
    }

    /** Resolve aliases deterministically when old and imported libraries use different public IDs. */
    internal fun restore(
        imported: List<FollowGroup>,
        rooms: List<LiveRoom>,
        existing: List<FollowGroup> = emptyList(),
        previousRooms: List<LiveRoom> = emptyList(),
        aliasRooms: List<LiveRoom> = emptyList()
    ): List<FollowGroup> {
        require(imported.size <= MAX_GROUPS) { "备份中的关注分组过多" }
        val directBest = HashMap<String, DirectMatch>(rooms.size * 2)
        for (room in rooms) {
            val target = room.followKey
            for ((key, tier) in classifyRoomKeys(room)) {
                val candidate = DirectMatch(tier = tier, target = target)
                val existingMatch = directBest[key]
                if (existingMatch == null || candidate < existingMatch) {
                    directBest[key] = candidate
                }
            }
        }
        val keys = HashMap<String, String>(directBest.size * 2)
        for ((key, match) in directBest) {
            keys[key] = match.target
        }

        val allAliasRooms = when {
            aliasRooms.isEmpty() -> previousRooms
            previousRooms.isEmpty() -> aliasRooms
            else -> previousRooms + aliasRooms
        }
        val hasUnresolvedGroupMember = existing.any { group ->
            group.roomKeys.any { it.lowercase(Locale.ROOT) !in keys }
        } || imported.any { group ->
            group.roomKeys.any { it.lowercase(Locale.ROOT) !in keys }
        }
        if (hasUnresolvedGroupMember && allAliasRooms.isNotEmpty()) {
            val keyToId = HashMap<String, Int>(directBest.size + allAliasRooms.size * 2)
            val keyStrings = ArrayList<String>(directBest.size + allAliasRooms.size * 2)
            fun internKey(key: String): Int {
                val existingId = keyToId[key]
                if (existingId != null) return existingId
                val newId = keyStrings.size
                keyToId[key] = newId
                keyStrings.add(key)
                return newId
            }

            for (key in directBest.keys) {
                internKey(key)
            }

            val roomCount = allAliasRooms.size
            val roomIncidencesKeys = Array(roomCount) { IntArray(0) }
            val roomIncidencesRanks = Array(roomCount) { IntArray(0) }
            for (roomIdx in 0 until roomCount) {
                val ranked = classifyRoomKeys(allAliasRooms[roomIdx])
                val rKeys = IntArray(ranked.size)
                val rRanks = IntArray(ranked.size)
                var i = 0
                for ((key, rank) in ranked) {
                    rKeys[i] = internKey(key)
                    rRanks[i] = rank
                    i++
                }
                roomIncidencesKeys[roomIdx] = rKeys
                roomIncidencesRanks[roomIdx] = rRanks
            }

            val numKeys = keyStrings.size
            val keyDegree = IntArray(numKeys)
            for (roomIdx in 0 until roomCount) {
                for (keyId in roomIncidencesKeys[roomIdx]) {
                    keyDegree[keyId]++
                }
            }
            val keyHead = IntArray(numKeys + 1)
            var totalEdges = 0
            for (keyId in 0 until numKeys) {
                keyHead[keyId] = totalEdges
                totalEdges += keyDegree[keyId]
            }
            keyHead[numKeys] = totalEdges

            val edgeRoomIdx = IntArray(totalEdges)
            val edgeRoleRank = IntArray(totalEdges)
            val writePos = keyHead.copyOf(numKeys)
            for (roomIdx in 0 until roomCount) {
                val rKeys = roomIncidencesKeys[roomIdx]
                val rRanks = roomIncidencesRanks[roomIdx]
                for (i in rKeys.indices) {
                    val keyId = rKeys[i]
                    val pos = writePos[keyId]++
                    edgeRoomIdx[pos] = roomIdx
                    edgeRoleRank[pos] = rRanks[i]
                }
            }

            val settledKey = BooleanArray(numKeys)
            val settledRoom = BooleanArray(roomCount)
            val bestKeyState = arrayOfNulls<RouteState>(numKeys)
            val bestRoomState = arrayOfNulls<RouteState>(roomCount)
            val pq = PriorityQueue<QueueNode>()

            for ((key, match) in directBest) {
                val keyId = keyToId.getValue(key)
                val seedState = RouteState(
                    hops = 0,
                    roleCost = 0,
                    directTier = match.tier,
                    target = match.target
                )
                bestKeyState[keyId] = seedState
                if (keyDegree[keyId] > 0) {
                    pq.add(QueueNode(state = seedState, isRoom = false, id = keyId))
                } else {
                    settledKey[keyId] = true
                }
            }

            while (pq.isNotEmpty()) {
                val node = pq.poll() ?: break
                if (!node.isRoom) {
                    val keyId = node.id
                    if (settledKey[keyId]) continue
                    settledKey[keyId] = true
                    val state = node.state
                    if (keyStrings[keyId] !in keys) keys[keyStrings[keyId]] = state.target
                    val start = keyHead[keyId]
                    val end = keyHead[keyId + 1]
                    for (edgeIdx in start until end) {
                        val roomIdx = edgeRoomIdx[edgeIdx]
                        if (settledRoom[roomIdx]) continue
                        val candidate = RouteState(
                            hops = state.hops + 1,
                            roleCost = state.roleCost + edgeRoleRank[edgeIdx],
                            directTier = state.directTier,
                            target = state.target
                        )
                        val prev = bestRoomState[roomIdx]
                        if (prev == null || candidate < prev) {
                            bestRoomState[roomIdx] = candidate
                            pq.add(QueueNode(state = candidate, isRoom = true, id = roomIdx))
                        }
                    }
                } else {
                    val roomIdx = node.id
                    if (settledRoom[roomIdx]) continue
                    settledRoom[roomIdx] = true
                    val state = node.state
                    val rKeys = roomIncidencesKeys[roomIdx]
                    val rRanks = roomIncidencesRanks[roomIdx]
                    for (i in rKeys.indices) {
                        val nextKeyId = rKeys[i]
                        if (settledKey[nextKeyId]) continue
                        val candidate = RouteState(
                            hops = state.hops,
                            roleCost = state.roleCost + rRanks[i],
                            directTier = state.directTier,
                            target = state.target
                        )
                        val prev = bestKeyState[nextKeyId]
                        if (prev == null || candidate < prev) {
                            bestKeyState[nextKeyId] = candidate
                            pq.add(QueueNode(state = candidate, isRoom = false, id = nextKeyId))
                        }
                    }
                }
            }
        }

        val result = mutableListOf<FollowGroup>()
        for (group in existing + imported) {
            val name = group.name.trim()
            val index = result.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            val members = group.roomKeys.mapNotNullTo(linkedSetOf()) { keys[it.lowercase(Locale.ROOT)] }
            if (index >= 0) {
                val saved = result[index]
                result[index] = saved.copy(roomKeys = saved.roomKeys + members)
            } else {
                val error = nameError(name, result, null)
                require(error == null) { error.orEmpty() }
                val id = group.id.takeIf { id ->
                    id.length in 1..64 && id != UNGROUPED && result.none { it.id == id } &&
                        id.all { it.isLetterOrDigit() || it == '-' || it == '_' }
                } ?: UUID.randomUUID().toString()
                result.add(FollowGroup(id, name, members))
            }
        }
        return result
    }

    fun select(rooms: List<LiveRoom>, groups: List<FollowGroup>, selectedId: String?): List<LiveRoom> {
        if (selectedId == UNGROUPED) {
            val assigned = groups.flatMapTo(hashSetOf()) { it.roomKeys }
            return rooms.filterNot { it.followKey in assigned }
        }
        val selected = groups.firstOrNull { it.id == selectedId } ?: return rooms
        return rooms.filter { it.followKey in selected.roomKeys }
    }
}
