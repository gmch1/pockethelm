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

internal data class ReviewFile(val turn: String, val itemId: String, val file: FilePatch, val fileIndex: Int = 0) {
    val version by lazy { file.versionOverride.ifBlank { digestParts(turn, itemId, file.path, file.diff).take(12) } }
    fun citation(index: Int): String {
        val line = file.diff.lines()[index]
        return "请复查 ${file.path} · 补丁第 ${index + 1} 行 · 版本 $version\n> $line"
    }
}

internal fun reviewFiles(items: List<TimelineItem>) = items.asReversed().flatMap { item ->
    item.files.mapIndexed { idx, patch -> ReviewFile(item.turnId, item.id, patch, idx) }
}

private data class ReviewSelection(val turn: String, val itemId: String, val fileIndex: Int)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReviewSheet(state: UiState, vm: RemoteViewModel, close: () -> Unit) {
    val files = remember(state.items) { reviewFiles(state.items) }
    var selectedKey by remember { mutableStateOf<ReviewSelection?>(null) }
    var wrap by remember { mutableStateOf(true) }
    var hydrateError by remember { mutableStateOf<String?>(null) }
    var hydrateLoading by remember { mutableStateOf(false) }
    var hydrateAttempt by remember { mutableStateOf(0) }
    val file = selectedKey?.let { key ->
        files.firstOrNull { it.turn == key.turn && it.itemId == key.itemId && it.fileIndex == key.fileIndex }
    }
    LaunchedEffect(file?.turn, file?.itemId, file?.file?.truncated, hydrateAttempt) {
        if (file != null && file.file.truncated && state.connected) {
            hydrateLoading = true
            hydrateError = null
            try {
                vm.hydrateFileChange(file.itemId, file.turn)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                hydrateError = e.message ?: "完整改动加载失败"
            } finally {
                hydrateLoading = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row {
                Text(file?.file?.path ?: "历史改动", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (file != null) TextButton({ selectedKey = null; hydrateError = null }) { Text("返回") }
            }
            if (file == null) {
                Text("仅展示已加载消息中的改动，非实时工作区状态。")
                if (files.isEmpty()) Text("暂无文件改动记录", Modifier.padding(vertical = 12.dp))
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(files) { patch ->
                        val lineCount = if (patch.file.truncated && patch.file.originalLines > 0) patch.file.originalLines
                            else patch.file.diff.lines().size
                        Column(Modifier.fillMaxWidth().clickable {
                            hydrateError = null
                            selectedKey = ReviewSelection(patch.turn, patch.itemId, patch.fileIndex)
                        }.padding(vertical = 12.dp)) {
                            Text(patch.file.path)
                            Text("轮次 ${patch.turn.takeLast(8).ifBlank { "未知" }} · $lineCount 行" +
                                if (patch.file.truncated) "（点开加载全文）" else "",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                    }
                }
            } else {
                val valid = !file.file.truncated && file in files && !state.historyCached && !state.editorLoading
                if (hydrateLoading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                hydrateError?.let { err ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(err, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        TextButton({ hydrateAttempt++ }, enabled = state.connected && !hydrateLoading) { Text("重试") }
                    }
                }
                Text(when {
                    file.file.truncated && hydrateLoading -> "正在加载完整改动…"
                    file.file.truncated -> "当前仅显示节选，加载完整改动后可引用行号"
                    valid -> "点击任意行可引用到输入框"
                    else -> "内容已变化或尚未同步，请重新打开"
                })
                TextButton({ wrap = !wrap }) { Text(if (wrap) "关闭自动换行" else "自动换行") }
                val scroll = rememberScrollState()
                val lines = remember(file.file.diff) { file.file.diff.lines() }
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
        text = { Text("确认后会把执行指令填入输入框，修改后再发。") },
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
