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
    var dismissUnknown by remember { mutableStateOf<QueuedMessage?>(null) }
    var confirm by remember { mutableStateOf<ChatRow?>(null) }
    val viewer = rememberPhotoViewer(loader)
    if (rows.isEmpty() && backup == null) {
        LaunchedEffect(Unit) { expanded = false; confirm = null }
        return
    }
    val colors = MaterialTheme.colorScheme
    val label = if (rows.isEmpty()) "保留的消息" else "待发送 ${rows.size}"
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
        shape = RoundedCornerShape(14.dp), color = colors.surfaceContainer) {
        Row(Modifier.clickable { expanded = true }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Queue, null, Modifier.size(18.dp), tint = colors.primary)
            Text(label, fontSize = 13.sp, color = colors.primary)
            Text(if (backup != null) "查看旧版保留的消息" else rows.first().summary, Modifier.weight(1f),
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
        Text(if (state.useHost) "手机离线后，开发机会继续处理排队的消息。" else "复制只会把文字放到剪贴板。", Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            color = colors.onSurfaceVariant, fontSize = 13.sp)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (backup != null) item(key = "backup-${backup.clientId}") {
                val copy = OutgoingMessage(state.selected?.id.orEmpty(), backup.clientId, backup.text,
                    OutgoingState.UNCERTAIN, photos = backup.photos)
                val row = ChatRow("backup", outgoing = copy)
                QueueEntry(row, viewer, "旧版保留的消息，请检查是否已发送",
                    if (pending != null) null else "删除副本", true) { confirm = row }
            }
            items(rows, key = { it.key }) { row ->
                val item = row.queued
                val local = state.useHost && item != null && item.hostRevision > 0
                val external = state.useHost && item != null && !local
                val mutable = !external && (!local || item.hostState in listOf("waiting", "paused"))
                val action = when {
                    item != null && mutable -> "移出队列"
                    row.outgoing?.state == OutgoingState.FAILED -> "移除失败记录"
                    else -> null
                }
                val status = when {
                    external -> "已交给 Codex"
                    item?.hostState == "unknown" -> "还没确认是否发出，请先别重发"
                    item?.hostState == "dispatching" -> "正在发送…"
                    item?.hostState == "paused" -> "已暂停"
                    else -> row.outgoing?.let(::outgoingStatusLabel) ?: "已排队"
                }
                QueueEntry(row, viewer, status, action, item == null || canRemove) { confirm = row }
                if (item != null && !external) {
                    val index = state.queue.indexOf(item)
                    val ordered = !state.useHost || state.queue.all { it.hostState == "waiting" }
                    val session = state.selected
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (mutable) {
                            TextButton({ editing = item }, enabled = canRemove) { Text("编辑") }
                            if (ordered && state.queue.size > 1) {
                                IconButton({ vm.changeQueue(item, state.queue, direction = -1) },
                                    enabled = canRemove && index > 0) { Icon(Icons.Outlined.ArrowUpward, "上移") }
                                IconButton({ vm.changeQueue(item, state.queue, direction = 1) },
                                    enabled = canRemove && index in 0 until state.queue.lastIndex) {
                                    Icon(Icons.Outlined.ArrowDownward, "下移")
                                }
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (local && session != null) {
                            val canAct = canRemove && !state.stopping
                            when (item.hostState) {
                                "waiting" -> if (session.activeTurnId.isNotBlank() && session.runtime == "active" &&
                                    session.canAcceptDirectInput != false && state.queue.none { it.hostState == "unknown" }) {
                                    TextButton({ vm.hostQueueAction(item, session) }, enabled = canAct) { Text("立即发送") }
                                }
                                "paused" -> TextButton({ vm.hostQueueAction(item, session) }, enabled = canAct) { Text("继续排队") }
                                "unknown" -> TextButton({ dismissUnknown = item }, enabled = canAct) { Text("我已检查") }
                            }
                        }
                    }
                }
            }
        }
    }
    dismissUnknown?.let { entry ->
        val session = state.selected
        AlertDialog(onDismissRequest = { dismissUnknown = null },
            title = { Text("已检查过聊天记录吗？") },
            text = { Text("移除这条记录后，后面的消息可以继续发送。这条消息不会重发。") },
            confirmButton = { TextButton({
                dismissUnknown = null
                if (session != null) vm.hostQueueAction(entry, session)
            }, enabled = canRemove && entry in state.queue && session != null) { Text("移除记录") } },
            dismissButton = { TextButton({ dismissUnknown = null }) { Text("先不移除") } })
    }
    editing?.let { entry ->
        val original = entry.photos?.caption ?: entry.text
        var value by remember(entry) { mutableStateOf(original) }
        val unchanged = entry in state.queue
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("编辑排队消息") },
            text = {
                Column {
                    Text(if (!unchanged) "这条消息刚刚改过，请重新打开。" else "只修改文字，图片会保留。")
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
