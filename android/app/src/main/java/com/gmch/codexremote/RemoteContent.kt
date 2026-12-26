package com.gmch.codexremote

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

internal val LocalCodexContent = staticCompositionLocalOf<RemoteViewModel?> { null }

internal data class RemoteFile(val path: String, val size: Long, val modified: Long, val stamp: String = "") {
    val name get() = path.substringAfterLast('/')
    val version get() = "$stamp:$modified:$size:$path"
    val text get() = ReplyImagePaths.isTextFile(name)
    val downloadable get() = size in 0..MAX_FILE
    companion object { const val MAX_FILE = 20L * 1024 * 1024 }
}

@Composable
internal fun FileCard(path: String) {
    val vm = LocalCodexContent.current ?: return
    var open by remember(path) { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
        Text("文件 · ${path.substringAfterLast('/')}", maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (open) FileDialog(vm, path) { open = false }
}

@Composable
private fun FileDialog(vm: RemoteViewModel, path: String, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember(path) { mutableStateOf<RemoteFile?>(null) }
    var status by remember(path) { mutableStateOf("正在读取文件信息…") }
    var busy by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf<String?>(null) }
    var staged by remember { mutableStateOf<java.io.File?>(null) }
    val owner = remember(path) { vm.attachmentScope() }
    DisposableEffect(Unit) {
        onDispose { staged?.delete(); staged = null }
    }
    fun runTask(checkScope: Boolean = true, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (checkScope) check(vm.attachmentScope() == owner) { "连接已变化，请重新打开" }
                action()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "读取失败" }
            finally { busy = false }
        }
    }
    LaunchedEffect(path) {
        runTask {
            val file = vm.fileInfo(path)
            info = file
            status = if (file.downloadable) "${file.size} 字节 · 保存在开发机" else "文件超过 20 MiB，无法直接保存"
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val local = staged
        staged = null
        if (uri == null) {
            local?.delete()
            if (local != null) status = "已取消保存"
            return@rememberLauncherForActivityResult
        }
        if (local == null || !local.exists()) {
            status = "临时文件已失效，请重新保存"
            return@rememberLauncherForActivityResult
        }
        runTask(checkScope = false) {
            try {
                status = "正在保存…"
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out ->
                        local.inputStream().use { it.copyTo(out, 65536) }
                    }
                }
                status = "文件已保存"
            } finally {
                local.delete()
            }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text(path.substringAfterLast('/')) },
        text = {
            Column {
                SelectionContainer { Text(path, style = MaterialTheme.typography.bodySmall) }
                Text(status)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                info?.takeIf { it.text && it.size in 0..1_048_576 }?.let { file ->
                    TextButton({ runTask { text = vm.readFile(file, 1_048_576).toString(Charsets.UTF_8) } },
                        enabled = !busy) { Text("预览文本") }
                }
            }
        },
        confirmButton = {
            TextButton({
                val file = info ?: return@TextButton
                runTask {
                    status = "正在从开发机下载…"
                    staged?.delete()
                    val temp = withContext(Dispatchers.IO) {
                        java.io.File.createTempFile("pockethelm-dl-", ".tmp", context.cacheDir)
                    }
                    try {
                        vm.downloadFileToLocal(file, temp, RemoteFile.MAX_FILE)
                        staged = temp
                        status = "已下载，请选择保存位置"
                        save.launch(file.name)
                    } catch (e: Throwable) {
                        if (staged === temp) staged = null
                        temp.delete()
                        throw e
                    }
                }
            }, enabled = info?.downloadable == true && !busy) { Text("保存到手机") }
        },
        dismissButton = { TextButton(close) { Text(if (busy) "取消" else "关闭") } })
    text?.let { TextReader(it, "文本预览") { text = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TextReader(text: String, title: String, monospace: Boolean = false, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp))
        val chunks = remember(text) { text.chunked(4000) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp)) {
            items(chunks) { chunk ->
                SelectionContainer {
                    if (monospace) Text(chunk, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 12.sp)
                    else Text(chunk)
                }
            }
        }
    }
}

@Composable
internal fun LongMessage(item: TimelineItem, label: String) {
    val vm = LocalCodexContent.current
    var open by remember(item.id) { mutableStateOf(false) }
    TextButton({ open = true }) { Text(if (item.originalLength > 0) "查看全文（当前为节选）" else "展开完整内容") }
    if (open) {
        var full by remember(item.id) { mutableStateOf(item.text) }
        var title by remember(item.id) { mutableStateOf(label) }
        LaunchedEffect(item.id) {
            if (item.originalLength > 0) {
                title = "正在读取完整内容…"
                try {
                    full = checkNotNull(vm).readFullMessage(item)
                    title = label
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { title = "全文加载失败，当前显示节选" }
            }
        }
        TextReader(full, title) { open = false }
    }
}
