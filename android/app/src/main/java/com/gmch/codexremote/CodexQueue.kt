package com.gmch.codexremote

import android.content.ClipData
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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

internal fun codexQueueStatus(row: ChatRow, useHost: Boolean): String {
    val item = row.queued
    return when {
        row.outgoing?.state == OutgoingState.SENDING -> "正在排队…"
        row.outgoing != null -> outgoingStatusLabel(row.outgoing)
        item?.hostState == "unknown" -> "还没确认是否发出，请先别重发"
        item?.hostState == "dispatching" -> "正在发送…"
        item?.hostState == "paused" -> "已暂停"
        useHost && item?.hostRevision == 0L -> "已交给 Codex"
        else -> "已排队"
    }
}

/** A row can be promoted only while its owner and target are still current. */
internal fun canInsertQueued(state: UiState, item: QueuedMessage, expectedTurn: String): Boolean {
    val session = state.selected ?: return false
    // The serialized action owns busy while rechecking the target. Gate taps separately.
    return state.useHost && state.connected && !state.sending && !state.stopping &&
        !state.historyCached && state.queueError == null && state.uncertain == null &&
        item.hostRevision > 0 && item.hostState == "waiting" && item in state.queue &&
        expectedTurn.isNotBlank() && expectedTurn == session.activeTurnId && session.runtime == "active" &&
        session.canAcceptDirectInput != false && state.queue.none { it.hostState == "unknown" }
}

@Composable
private fun QueueHandoff(item: QueuedMessage, vm: RemoteViewModel) {
    var delayed by remember(item.clientId) { mutableStateOf(false) }
    LaunchedEffect(item.clientId) {
        kotlinx.coroutines.delay(600)
        vm.retryHistory()
        kotlinx.coroutines.delay(3500)
        delayed = true
    }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(item.photos?.caption?.ifBlank { "图片" } ?: item.text, fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (delayed) "已离开队列，还没在对话中找到。" else "已离开队列，正在更新对话…",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (delayed) TextButton(vm::retryHistory) { Text("刷新") }
        IconButton({ vm.dismissQueueHandoff(item) }) { Icon(Icons.Outlined.Close, "关闭提示") }
    }
}

/** Keep the selected entry separate from the draft and from its position in the queue. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexQueue(rows: List<ChatRow>, state: UiState, loader: PhotoLoader, vm: RemoteViewModel) {
    val recovered = remember(state.recoveredQueue) { state.recoveredQueue?.let(CodexSubmission::restore) }
    val pending = remember(state.uncertain) {
        state.uncertain?.takeIf { it.optBoolean("fromQueue") }?.let(CodexSubmission::restore)
    }
    val backup = pending ?: recovered
    var expanded by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<QueuedMessage?>(null) }
    var dismissUnknown by remember { mutableStateOf<QueuedMessage?>(null) }
    var confirm by remember { mutableStateOf<ChatRow?>(null) }
    val viewer = rememberPhotoViewer(loader)
    state.queueHandoff?.takeIf { item ->
        state.connected && rows.none { it.clientId == item.clientId } &&
            state.items.none { it.kind == "userMessage" && it.clientId == item.clientId }
    }?.let { QueueHandoff(it, vm) }
    fun close() { expanded = false; chosen = null; confirm = null; editing = null; dismissUnknown = null }
    fun show(row: ChatRow?) {
        chosen = row?.key
        turn = state.selected?.activeTurnId.orEmpty()
        expanded = true
    }
    if (rows.isEmpty() && backup == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = MaterialTheme.colorScheme
    val label = if (rows.isEmpty()) "保留的消息" else "待发送 ${rows.size}"
    QueueDock(rows, label, { show(null) }, { show(it) }) { codexQueueStatus(it, state.useHost) }
    if (!expanded) return
    val shown = if (chosen == null) rows else rows.filter { it.key == chosen }
    if (chosen != null && shown.isEmpty()) {
        LaunchedEffect(chosen) { close() }
        return
    }
    val canRemove = state.connected && !state.busy && !state.sending && !state.historyCached && state.queueError == null
    ModalBottomSheet(onDismissRequest = ::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(if (chosen == null) label else "消息操作", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        state.error?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = colors.error) }
        Text(when {
            shown.any { it.queued != null } && !state.useHost -> "直连时可以编辑和排序。要插入当前任务，请在排队前开启开发机服务。"
            state.useHost && shown.any { it.queued?.hostRevision == 0L } -> "已交给 Codex 的消息不能再插入当前任务。"
            else -> "排队的消息会按顺序发送。"
        }, Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            color = colors.onSurfaceVariant, fontSize = 13.sp)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (chosen == null && backup != null) item(key = "backup-${backup.clientId}") {
                val copy = OutgoingMessage(state.selected?.id.orEmpty(), backup.clientId, backup.text,
                    OutgoingState.UNCERTAIN, photos = backup.photos)
                val row = ChatRow("backup", outgoing = copy)
                QueueEntry(row, viewer, "旧版保留的消息，请检查是否已发送",
                    if (pending != null) null else "删除副本", true) { confirm = row }
            }
            items(shown, key = { it.key }) { row ->
                val item = row.queued
                val local = state.useHost && item != null && item.hostRevision > 0
                val external = state.useHost && item != null && !local
                val mutable = !external && (!local || item.hostState in listOf("waiting", "paused"))
                val action = when {
                    item != null && mutable -> "移出队列"
                    row.outgoing?.state == OutgoingState.FAILED -> "移除失败记录"
                    else -> null
                }
                QueueEntry(row, viewer, codexQueueStatus(row, state.useHost), action, item == null || canRemove,
                    onChoose = if (chosen == null) ({ show(row) }) else null) { confirm = row }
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
                                "waiting" -> if (canInsertQueued(state, item, turn)) {
                                    FilledTonalButton({ vm.hostQueueAction(item, session) }, enabled = canAct) { Text("插入当前任务") }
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

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun QueueEntry(row: ChatRow, viewer: PhotoViewer, status: String, action: String?,
    enabled: Boolean, onChoose: (() -> Unit)? = null, onAction: () -> Unit) {
    val text = row.photos?.caption ?: row.text
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val modifier = if (onChoose == null) Modifier else Modifier.combinedClickable(
        onClick = onChoose, onLongClickLabel = "消息操作", onLongClick = onChoose)
    OutlinedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                if (text.isNotBlank()) IconButton({
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("消息", text))) }
                }) { Icon(Icons.Outlined.ContentCopy, "复制原文", Modifier.size(19.dp)) }
                if (action != null) TextButton(onAction, enabled = enabled) { Text(action) }
            }
            row.photos?.let { PhotoGallery(it.ids, row.clientId, viewer) }
            if (text.isNotBlank()) Text(text, fontSize = 15.sp, lineHeight = 22.sp,
                maxLines = if (onChoose == null) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
        }
    }
}
