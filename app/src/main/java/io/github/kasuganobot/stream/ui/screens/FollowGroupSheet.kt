package io.github.kasuganobot.stream.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.ui.components.sheetSystemPadding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FollowGroupSheet(
    groups: List<FollowGroup>,
    rooms: List<LiveRoom>,
    target: LiveRoom?,
    onEdit: suspend (FollowGroupEdit) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable { mutableStateOf(groups.isEmpty()) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<FollowGroup?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val selectedGroup = groups.firstOrNull { it.id == editingId }
    val selectedIds = remember(groups, target) {
        groups.filter { target?.followKey in it.roomKeys }.mapTo(hashSetOf()) { it.id }
    }

    fun commit(edit: FollowGroupEdit) {
        if (saving) return
        saving = true
        failure = null
        scope.launch {
            try {
                onEdit(edit)
                editing = false
                editingId = null
                deleting = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = if (e is IllegalArgumentException) e.message else "保存失败，请重试"
                deleting = null
            } finally {
                saving = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().sheetSystemPadding()
                .padding(horizontal = 20.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (failure != null) Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
            if (editing) {
                GroupEditor(
                    group = selectedGroup, groups = groups, rooms = rooms,
                    initialRoom = target, saving = saving, onSave = ::commit,
                    onCancel = {
                        if (groups.isEmpty()) onDismiss() else {
                            editing = false
                            editingId = null
                            failure = null
                        }
                    }
                )
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (target == null) "关注分组" else "设置关注分组",
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold
                        )
                        Text(
                            target?.let { "${it.streamerName} · 可加入多个分组" }
                                ?: "跨平台整理关注，长按主播卡片也可分组",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(onClick = onDismiss, enabled = !saving) { Text("完成") }
                }
                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(groups, key = { it.id }) { group ->
                        val selected = group.id in selectedIds
                        val live = rooms.count { it.status == LiveStatus.LIVE && it.followKey in group.roomKeys }
                        val edit = {
                            editingId = group.id
                            editing = true
                            failure = null
                        }
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .then(
                                        if (target == null) Modifier.clickable(enabled = !saving, onClick = edit)
                                        else Modifier.toggleable(selected, enabled = !saving, role = Role.Checkbox) {
                                            val ids = if (it) selectedIds + group.id else selectedIds - group.id
                                            commit(FollowGroupEdit.Assign(target.followKey, ids))
                                        }
                                    )
                                    .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 6.dp)
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Filled.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Text(group.name, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text("${group.roomKeys.size} 位主播 · $live 位直播中",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                if (target == null) {
                                    IconButton(onClick = edit, enabled = !saving) {
                                        Icon(Icons.Filled.Edit, "编辑${group.name}")
                                    }
                                    IconButton(onClick = { deleting = group }, enabled = !saving) {
                                        Icon(Icons.Filled.DeleteOutline, "删除${group.name}")
                                    }
                                } else {
                                    Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.padding(10.dp))
                                }
                            }
                        }
                    }
                }
                FilledTonalButton(
                    onClick = { editingId = null; editing = true; failure = null },
                    enabled = !saving && groups.size < FollowGroups.MAX_GROUPS,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Filled.Add, null)
                    Text("新建分组")
                }
            }
        }
    }
    deleting?.let { group ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除「${group.name}」？") },
            text = { Text("组内主播仍然保留在关注列表和其他分组中。") },
            confirmButton = {
                TextButton(onClick = { commit(FollowGroupEdit.Delete(group.id)) }, enabled = !saving) {
                    Text("删除分组", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.GroupEditor(
    group: FollowGroup?,
    groups: List<FollowGroup>,
    rooms: List<LiveRoom>,
    initialRoom: LiveRoom?,
    saving: Boolean,
    onSave: (FollowGroupEdit.Save) -> Unit,
    onCancel: () -> Unit
) {
    var name by rememberSaveable(group?.id) { mutableStateOf(group?.name.orEmpty()) }
    var search by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable(group?.id) {
        mutableStateOf((group?.roomKeys ?: listOfNotNull(initialRoom?.followKey)).toList())
    }
    val error = FollowGroups.nameError(name, groups, group?.id)
    val filtered = remember(search, rooms) {
        val q = search.trim()
        if (q.isEmpty()) rooms else rooms.filter {
            it.streamerName.contains(q, ignoreCase = true) || it.roomId.contains(q, ignoreCase = true) ||
                it.platform.displayName.contains(q, ignoreCase = true) || it.platform.shortName.contains(q, ignoreCase = true)
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (group == null) "新建分组" else "编辑分组",
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f))
        TextButton(onClick = onCancel, enabled = !saving) { Text("取消") }
        Button(
            onClick = { onSave(FollowGroupEdit.Save(group?.id, name, selected.toSet())) },
            enabled = error == null && !saving,
            shape = RoundedCornerShape(16.dp)
        ) { Text("保存") }
    }
    LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
        item {
            OutlinedTextField(
                value = name, onValueChange = { name = it }, singleLine = true,
                label = { Text("分组名称") },
                isError = error != null && name.isNotEmpty(),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            if (error != null && name.isNotEmpty()) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (rooms.isNotEmpty()) {
                OutlinedTextField(
                    value = search, onValueChange = { search = it }, singleLine = true,
                    placeholder = { Text("搜索主播、房间号或平台") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            Text(
                when {
                    rooms.isEmpty() -> "创建后可在关注页长按主播卡片加入分组"
                    filtered.isEmpty() -> "没有匹配的主播"
                    else -> "已选 ${selected.size} 位 · 可加入多个分组"
                },
                modifier = Modifier.padding(vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        items(filtered, key = { it.followKey }) { room ->
            val checked = room.followKey in selected
            Row(
                modifier = Modifier.fillMaxWidth()
                    .toggleable(checked, role = Role.Checkbox) { add ->
                        selected = if (add) {
                            if (room.followKey in selected) selected else selected + room.followKey
                        } else {
                            selected.filterNot { it == room.followKey }
                        }
                    }
                    .padding(vertical = 8.dp, horizontal = 4.dp)
                    .heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Checkbox(checked, onCheckedChange = null)
                Column(Modifier.weight(1f)) {
                    Text(room.streamerName.ifBlank { room.title }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${room.platform.shortName} · ${room.roomId}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
