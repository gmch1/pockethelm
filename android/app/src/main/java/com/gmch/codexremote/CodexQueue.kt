package com.gmch.codexremote

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gmch.codexremote.application.CodexSubmission
import kotlinx.coroutines.launch

/** A bounded summary above the composer. The editor never owns the server queue. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexQueue(rows: List<ChatRow>, state: UiState, loader: PhotoLoader, vm: RemoteViewModel) {
    val recovered = remember(state.recoveredQueue) { state.recoveredQueue?.let(CodexSubmission::restore) }
    val pending = remember(state.uncertain) {
        state.uncertain?.takeIf { it.optBoolean("fromQueue") }?.let(CodexSubmission::restore)
    }
    val backup = pending ?: recovered
    var expanded by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<QueuedMessage?>(null) }
    var confirm by remember { mutableStateOf<ChatRow?>(null) }
    val viewer = rememberPhotoViewer(loader)
    if (rows.isEmpty() && backup == null) {
        LaunchedEffect(Unit) { expanded = false; confirm = null }
        return
    }
    val colors = MaterialTheme.colorScheme
    val label = if (rows.isEmpty()) "队列副本" else "待发送 ${rows.size}"
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
        shape = RoundedCornerShape(14.dp), color = colors.surfaceContainer) {
        Row(Modifier.clickable { expanded = true }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Queue, null, Modifier.size(18.dp), tint = colors.primary)
            Text(label, fontSize = 13.sp, color = colors.primary)
            Text(if (backup != null) "查看旧版操作副本" else rows.first().summary, Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
            Icon(Icons.Outlined.ExpandLess, "查看待发送消息")
        }
    }
    if (!expanded) return
    fun close() { expanded = false; confirm = null }
    val canRemove = state.connected && !state.busy && !state.sending && !state.historyCached && state.queueError == null
    ModalBottomSheet(onDismissRequest = ::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(label, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        state.error?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = colors.error) }
        Text("复制不会发送，也不会移出队列。", Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            color = colors.onSurfaceVariant, fontSize = 13.sp)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (backup != null) item(key = "backup-${backup.clientId}") {
                val copy = OutgoingMessage(state.selected?.id.orEmpty(), backup.clientId, backup.text,
                    OutgoingState.UNCERTAIN, photos = backup.photos)
                val row = ChatRow("backup", outgoing = copy)
                QueueEntry(row, viewer, "旧版操作副本 · 请核对原队列和历史",
                    if (pending != null) null else "删除副本", true) { confirm = row }
            }
            items(rows, key = { it.key }) { row ->
                val action = when {
                    row.queued != null -> "移出队列"
                    row.outgoing?.state == OutgoingState.FAILED -> "移除失败记录"
                    else -> null
                }
                QueueEntry(row, viewer, row.outgoing?.let(::outgoingStatusLabel) ?: "已排队",
                    action, row.queued == null || canRemove) { confirm = row }
                row.queued?.let { entry ->
                    val index = state.queue.indexOf(entry)
                    Row {
                        TextButton({ editing = entry }, enabled = canRemove) { Text("编辑") }
                        TextButton({ vm.changeQueue(entry, state.queue, direction = -1) },
                            enabled = canRemove && index > 0) { Text("上移") }
                        TextButton({ vm.changeQueue(entry, state.queue, direction = 1) },
                            enabled = canRemove && index in 0 until state.queue.lastIndex) { Text("下移") }
                    }
                }
            }
        }
    }
    editing?.let { entry ->
        val original = entry.photos?.caption ?: entry.text
        var value by remember(entry) { mutableStateOf(original) }
        val unchanged = entry in state.queue
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("编辑排队消息") },
            text = {
                Column {
                    Text(if (!unchanged) "消息已变化，请重新打开" else "仅修改原队列的文字，保留图片。请勿在其他设备同时编辑。")
                    OutlinedTextField(value, { value = it }, maxLines = 8)
                }
            },
            confirmButton = { TextButton({
                vm.changeQueue(entry, state.queue, text = value)
                editing = null
            }, enabled = canRemove && unchanged && value != original && (value.isNotBlank() || entry.photos != null)) { Text("保存") } },
            dismissButton = { TextButton({ editing = null }) { Text("取消") } })
    }
    confirm?.let { row ->
        val copy = row.key == "backup"
        val valid = if (copy) recovered?.clientId == row.clientId && pending == null
            else row in rows && (row.queued == null || canRemove)
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(when {
                !valid -> "消息已变化，请重新确认"
                copy -> "删除本机副本？"
                row.queued != null -> "从开发机移出这条消息？"
                else -> "移除失败记录？"
            }) },
            text = { Text(row.summary, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton({
                confirm = null
                when {
                    copy -> vm.forgetRecoveredQueue(row.clientId)
                    row.queued != null -> vm.deleteQueued(row.queued)
                    row.outgoing != null -> vm.dismissFailed(row.outgoing)
                }
            }, enabled = valid) { Text("确认", color = colors.error) } },
            dismissButton = { TextButton({ confirm = null }) { Text("返回") } })
    }
}

@Composable
private fun QueueEntry(row: ChatRow, viewer: PhotoViewer, status: String, action: String?,
    enabled: Boolean, onAction: () -> Unit) {
    val text = row.photos?.caption ?: row.text
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                if (text.isNotBlank()) IconButton({
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("消息", text))) }
                }) { Icon(Icons.Outlined.ContentCopy, "复制原文", Modifier.size(19.dp)) }
                if (action != null) TextButton(onAction, enabled = enabled) { Text(action) }
            }
            row.photos?.let { PhotoGallery(it.ids, row.clientId, viewer) }
            if (text.isNotBlank()) SelectionContainer { Text(text, fontSize = 14.sp, lineHeight = 21.sp) }
        }
    }
}
