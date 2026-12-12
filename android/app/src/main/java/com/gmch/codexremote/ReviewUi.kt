package com.gmch.codexremote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gmch.codexremote.data.digestParts

internal data class ReviewFile(val turn: String, val itemId: String, val file: FilePatch) {
    val version by lazy { digestParts(turn, itemId, file.path, file.diff).take(12) }
    fun citation(index: Int): String {
        val line = file.diff.lines()[index]
        return "请复查 ${file.path} · 补丁第 ${index + 1} 行 · 版本 $version\n> $line"
    }
}

internal fun reviewFiles(items: List<TimelineItem>) = items.asReversed().flatMap { item ->
    item.files.map { ReviewFile(item.turnId, item.id, it) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReviewSheet(state: UiState, vm: RemoteViewModel, close: () -> Unit) {
    val files = remember(state.items) { reviewFiles(state.items) }
    var selected by remember { mutableStateOf<ReviewFile?>(null) }
    var wrap by remember { mutableStateOf(true) }
    val file = selected
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row {
                Text(file?.file?.path ?: "已加载的历史改动", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (file != null) TextButton({ selected = null }) { Text("返回文件") }
            }
            if (file == null) {
                Text("按历史记录重建，不代表当前工作区。较早的改动请先加载历史。")
                if (files.isEmpty()) Text("尚无可重建的文件记录", Modifier.padding(vertical = 12.dp))
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(files) { patch ->
                        Column(Modifier.fillMaxWidth().clickable { selected = patch }.padding(vertical = 12.dp)) {
                            Text(patch.file.path)
                            Text("轮次 ${patch.turn.takeLast(8).ifBlank { "未知" }} · ${patch.file.diff.lines().size} 行",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                    }
                }
            } else {
                val valid = file in files && !state.historyCached && !state.editorLoading
                Text(if (valid) "点击补丁行，追加到草稿后再编辑发送" else "历史内容已变化或尚未同步，请重新选择")
                TextButton({ wrap = !wrap }) { Text(if (wrap) "关闭自动换行" else "自动换行") }
                val scroll = rememberScrollState()
                val lines = remember(file) { file.file.diff.lines() }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(lines.size) { index ->
                        val line = lines[index]
                        val color = when {
                            line.startsWith("+") -> MaterialTheme.colorScheme.primary
                            line.startsWith("-") -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        Text("${index + 1}  $line", Modifier.fillMaxWidth().clickable(enabled = valid) {
                            if (vm.quoteChange(file, index)) close()
                        }.then(if (wrap) Modifier else Modifier.horizontalScroll(scroll)).padding(vertical = 4.dp),
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = color, softWrap = wrap)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlanActions(item: TimelineItem) {
    val vm = LocalCodexContent.current ?: return
    val state by vm.state.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    Row {
        TextButton({ vm.appendDraft("请修改以上计划，要求如下：\n") }) { Text("修订计划") }
        TextButton({ confirm = true }, enabled = state.connected && !state.busy && !state.historyCached &&
            item.originalLength == 0 && item.text.isNotBlank() && state.selected?.runtime != "active") { Text("准备执行") }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("准备执行这份计划？") },
        text = { Text("向开发机获取执行提示，追加到草稿。请核对后手动发送。") },
        confirmButton = { TextButton({ confirm = false; vm.preparePlan(item) }) { Text("准备") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

private val patchReference = Regex("""(?m)^请复查 (.+) · 补丁第 ([0-9]+) 行 · 版本 ([a-f0-9]{12})$""")

/** A reference to an older patch stays readable, but may not be sent as a current-line comment. */
internal fun staleCitation(draft: String, items: List<TimelineItem>): Boolean {
    if (!draft.contains(" · 补丁第 ")) return false
    val files = reviewFiles(items)
    return patchReference.findAll(draft).any { match ->
        val latest = files.firstOrNull { it.file.path == match.groupValues[1] }
        latest == null || latest.version != match.groupValues[3]
    }
}
