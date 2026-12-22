package io.github.kasuganobot.stream.core.model

import java.util.Locale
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

    fun applyEdit(
        groups: List<FollowGroup>,
        rooms: List<LiveRoom>,
        edit: FollowGroupEdit
    ): List<FollowGroup> = when (edit) {
        is FollowGroupEdit.Save -> {
            val error = nameError(edit.name, groups, edit.id)
            require(error == null) { error.orEmpty() }
            require(edit.id == null || groups.any { it.id == edit.id }) { "分组已删除" }
            val members = rooms.mapNotNullTo(linkedSetOf()) { it.followKey.takeIf(edit.roomKeys::contains) }
            val updated = FollowGroup(edit.id ?: UUID.randomUUID().toString(), edit.name.trim(), members)
            if (edit.id == null) groups + updated else groups.map { if (it.id == edit.id) updated else it }
        }
        is FollowGroupEdit.Delete -> groups.filterNot { it.id == edit.id }
        is FollowGroupEdit.Assign -> {
            require(rooms.any { it.followKey == edit.roomKey }) { "主播已取消关注" }
            groups.map { group ->
                val include = group.id in edit.groupIds
                when {
                    include == (edit.roomKey in group.roomKeys) -> group
                    include -> group.copy(roomKeys = group.roomKeys + edit.roomKey)
                    else -> group.copy(roomKeys = group.roomKeys - edit.roomKey)
                }
            }
        }
    }

    /** Resolve aliases when old and imported libraries use different public IDs. */
    internal fun restore(
        imported: List<FollowGroup>,
        rooms: List<LiveRoom>,
        existing: List<FollowGroup> = emptyList(),
        previousRooms: List<LiveRoom> = emptyList(),
        aliasRooms: List<LiveRoom> = emptyList()
    ): List<FollowGroup> {
        require(imported.size <= MAX_GROUPS) { "备份中的关注分组过多" }
        val keys = mutableMapOf<String, String>()
        for (room in rooms) {
            for (aliasKey in room.identityKeys()) {
                keys[aliasKey] = room.followKey
            }
        }
        rooms.forEach { keys[it.followKey] = it.followKey }
        val aliasSources = if (aliasRooms.isEmpty()) previousRooms else previousRooms + aliasRooms
        var changed = true
        while (changed) {
            changed = false
            for (aliasRoom in aliasSources) {
                val aliasKeys = aliasRoom.identityKeys()
                val resolved = aliasKeys.firstNotNullOfOrNull { keys[it] }
                    ?: keys[aliasRoom.followKey]
                    ?: continue
                if (keys.putIfAbsent(aliasRoom.followKey, resolved) == null) {
                    changed = true
                }
                for (aliasKey in aliasKeys) {
                    if (keys.putIfAbsent(aliasKey, resolved) == null) {
                        changed = true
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
