package com.gmch.codexremote

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** ACP cannot steer a running prompt. Only move an unsent local item to the head. */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun DshQueue(state: DshState, vm: DshViewModel) {
    if (state.queue.isEmpty()) return
    val rows = remember(state.queue) { state.queue.map { ChatRow("queue-${it.id}", queued = it) } }
    val label = "待发送 ${rows.size}"
    var shown by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<QueuedMessage?>(null) }
    var remove by remember { mutableStateOf<QueuedMessage?>(null) }
    QueueDock(rows, label, { selected = null; shown = true }, { selected = it.id; shown = true }) {
        if (state.promptInFlight) "已排队 · 保存在手机上" else "等待继续发送"
    }
    if (!shown) return
    val displayed = state.queue.filter { selected == null || it.id == selected }
    if (displayed.isEmpty()) {
        LaunchedEffect(selected) { shown = false; edit = null; remove = null }
        return
    }
    val canChange = state.sessionReady && !state.busy && !state.sending
    ModalBottomSheet(onDismissRequest = { shown = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(if (selected == null) label else "消息操作", Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.titleLarge)
        Text("DeepSeek 一次处理一条消息。排到第一条后，会等当前任务结束再发送。",
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp), fontSize = 13.sp)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp)) {
            items(displayed, key = { it.id }) { item ->
                val choose = { selected = item.id }
                Column(Modifier.fillMaxWidth().combinedClickable(onClick = choose, onLongClick = choose)) {
                    Text(item.text, maxLines = if (selected == null) 4 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.fillMaxWidth()) {
                        TextButton({ edit = item }, enabled = canChange) { Text("编辑") }
                        TextButton({ remove = item }, enabled = !state.busy) { Text("移出队列") }
                        Spacer(Modifier.weight(1f))
                        if (!state.promptInFlight || state.queue.first() != item) TextButton({
                            vm.promoteQueued(item)
                            shown = false
                        }, enabled = canChange) { Text(if (state.promptInFlight) "下一条发送" else "继续发送") }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    edit?.let { item ->
        var text by remember(item) { mutableStateOf(item.text) }
        AlertDialog(onDismissRequest = { edit = null }, title = { Text("编辑排队消息") },
            text = { OutlinedTextField(text, { text = it }, maxLines = 8) },
            confirmButton = { TextButton({ vm.editQueued(item, text); edit = null; shown = false },
                enabled = canChange && item in state.queue && text.isNotBlank() && text != item.text) { Text("保存") } },
            dismissButton = { TextButton({ edit = null }) { Text("取消") } })
    }
    remove?.let { item ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("移出队列？") },
            text = { Text(item.text, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton({ vm.removeQueued(item); remove = null }, enabled = item in state.queue) { Text("移出") } },
            dismissButton = { TextButton({ remove = null }) { Text("取消") } })
    }
}
