package com.gmch.codexremote

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

internal const val DOCUMENT_LIMIT = 8 * 1024 * 1024
internal fun referenceName(name: String) = name.isNotBlank() && !name.startsWith('.') &&
    name.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun documentName(raw: String): String {
    val safe = raw.replace(Regex("[^\\p{L}\\p{N}_.-]"), "_").takeLast(96)
    var offset = 0
    // Linux NAME_MAX minus UUID and separator. Preserve the extension.
    while (safe.substring(offset).toByteArray().size > 218) offset += Character.charCount(safe.codePointAt(offset))
    return safe.substring(offset).trimStart('.').ifEmpty { "document" }
}

internal suspend fun readDocument(resolver: ContentResolver, uri: Uri): Pair<String, ByteArray> {
    require(uri.scheme == "content") { "请选择文档" }
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "document"
    val bytes = ByteArrayOutputStream()
    checkNotNull(resolver.openInputStream(uri)).use { input ->
        val buffer = ByteArray(32768)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= DOCUMENT_LIMIT) { "文件不能超过 8 MiB" }
            bytes.write(buffer, 0, count)
        }
    }
    require(bytes.size() > 0) { "不能上传空文件" }
    return documentName(name) to bytes.toByteArray()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerActions(state: UiState, vm: RemoteViewModel, tools: () -> Unit, review: () -> Unit,
    photo: () -> Unit, canPhoto: Boolean) {
    val session = state.selected ?: return
    val scope = rememberCoroutineScope()
    val owner = vm.draftOwner()
    var fileOwner by rememberSaveable { mutableStateOf("") }
    var pending by rememberSaveable(owner) { mutableStateOf<Uri?>(null) }
    var browse by remember(owner) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var error by remember(owner) { mutableStateOf<String?>(null) }
    var upload by remember(owner) { mutableStateOf<Job?>(null) }
    val editable = !state.editorLoading && state.editorError == null && !state.sending
    fun startUpload(uri: Uri) {
        if (fileOwner != vm.draftOwner() || upload != null) return
        val expected = vm.attachmentScope()
        pending = null
        upload = scope.launch {
            try { vm.uploadDocument(uri, expected) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (owner == vm.draftOwner()) {
                    pending = uri
                    error = "上传未确认，可重新选择或重试。"
                }
            } finally { upload = null }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && fileOwner == vm.draftOwner()) {
            if (state.connected && state.documentUpload && editable) startUpload(uri) else pending = uri
        }
    }
    if (upload != null) AlertDialog(onDismissRequest = { upload?.cancel() },
        title = { Text("正在上传到开发机") }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
        confirmButton = { TextButton({ upload?.cancel() }) { Text("取消上传") } })
    pending?.takeIf { fileOwner == owner }?.let { uri ->
        fun clear() { pending = null; error = null }
        AlertDialog(onDismissRequest = ::clear, title = { Text("文件尚未加入草稿") },
            text = { Text(when {
                !state.connected -> if (state.busy) state.status else "连接已断开，重新连接后可继续上传。"
                !state.documentUpload -> "当前开发机服务不支持文件上传。"
                else -> error ?: "已保留选择，是否继续上传到当前开发机？"
            }) },
            confirmButton = {
                if (!state.connected) TextButton(vm::connect, enabled = !state.busy) { Text("重新连接") }
                else TextButton({ error = null; startUpload(uri) }, enabled = state.documentUpload && editable) { Text("继续上传") }
            }, dismissButton = { TextButton(::clear) { Text("取消") } })
    }
    if (pending == null) error?.let { message -> AlertDialog(onDismissRequest = { error = null }, text = { Text(message) },
        confirmButton = { TextButton({ error = null }) { Text("关闭") } }) }
    if (browse) ProjectReferences(vm, session, state.profile.root) { browse = false }
    FilledTonalIconButton({ menu = true }, Modifier.size(39.dp),
        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        if (state.attachmentsBusy) CircularProgressIndicator(Modifier.size(18.dp))
        else Icon(Icons.Outlined.Add, "附件与快捷命令")
    }
    if (menu) ModalBottomSheet(onDismissRequest = { menu = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp)) {
            item { Text("添加到草稿", Modifier.padding(14.dp), style = MaterialTheme.typography.titleMedium) }
            item { DropdownMenuItem({ Text("添加图片") }, { menu = false; photo() },
                leadingIcon = { Icon(Icons.Outlined.Photo, null) }, enabled = canPhoto) }
            item { DropdownMenuItem({ Text("引用项目文件") }, { menu = false; browse = true },
                leadingIcon = { Icon(Icons.Outlined.AlternateEmail, null) }, enabled = editable && state.connected) }
            if (state.documentUpload) item {
                DropdownMenuItem({
                    Column {
                        Text("上传手机文件并引用")
                        Text("最多 8 MiB · 开发机保留约 24 小时", fontSize = 12.sp)
                    }
                }, {
                    menu = false
                    fileOwner = owner
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: android.content.ActivityNotFoundException) { error = "系统没有可用的文件选择器" }
                }, leadingIcon = { Icon(Icons.Outlined.UploadFile, null) }, enabled = editable && upload == null)
            }
            item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
            item { DropdownMenuItem({ Text("技能、目标与权限") }, { menu = false; tools() },
                leadingIcon = { Icon(Icons.Outlined.Tune, null) }) }
            item { DropdownMenuItem({ Text("查看文件改动") }, { menu = false; review() },
                leadingIcon = { Icon(Icons.Outlined.Difference, null) }) }
            item { DropdownMenuItem({ Text("同步当前会话") }, { menu = false; vm.refresh() },
                leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, enabled = !state.busy) }
        }
    }
    if (state.draft == "@" || state.draft.endsWith(" @") || state.draft.endsWith("\n@")) {
        IconButton({ browse = true }, enabled = editable && state.connected) {
            Icon(Icons.Outlined.AlternateEmail, "引用项目文件")
        }
    }
}

@Composable
internal fun VoiceButton(state: UiState, vm: RemoteViewModel) {
    var speechOwner by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    error?.let { AlertDialog(onDismissRequest = { error = null }, text = { Text(it) },
        confirmButton = { TextButton({ error = null }) { Text("关闭") } }) }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (speechOwner == vm.draftOwner() && result.resultCode == Activity.RESULT_OK && !text.isNullOrBlank())
            vm.appendDraft(text)
    }
    ChatCircle(Icons.Outlined.MicNone, "语音输入", !state.editorLoading && state.editorError == null && !state.sending) {
        speechOwner = vm.draftOwner()
        try { speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)) }
        catch (_: android.content.ActivityNotFoundException) { error = "系统未安装语音识别服务" }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectReferences(vm: RemoteViewModel, session: SessionInfo, root: String, close: () -> Unit) {
    var folders by remember { mutableStateOf(emptyList<String>()) }
    var query by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val owner = remember { vm.attachmentScope() }
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (folders.isNotEmpty()) TextButton({ folders = folders.dropLast(1); query = "" }) { Text("上一级") }
                Text(folders.joinToString("/").ifEmpty { session.project }, maxLines = 2)
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("筛选当前目录") })
            key(folders, reload) {
                var files by remember { mutableStateOf<List<Pair<String, Boolean>>?>(null) }
                var error by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(Unit) {
                    try { files = vm.operations(session).entries(root, folders) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: "读取失败" }
                }
                when {
                    error != null -> TextButton({ reload++ }) { Text("$error · 重试") }
                    files == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> {
                        val matches = files.orEmpty().filter { it.first.contains(query, ignoreCase = true) }
                        if (matches.isEmpty()) Text("未找到文件", Modifier.padding(12.dp))
                        LazyColumn(Modifier.heightIn(max = 420.dp)) {
                            items(matches) { (name, directory) ->
                                TextButton({
                                    if (directory) { folders = folders + name; query = "" }
                                    else {
                                        if (vm.attachmentScope() == owner) {
                                            val draft = vm.state.value.draft
                                            val path = (folders + name).joinToString("/")
                                            if (draft == "@" || draft.endsWith(" @") || draft.endsWith("\n@"))
                                                vm.draft(draft + path)
                                            else vm.appendDraft("@$path")
                                        }
                                        close()
                                    }
                                }, Modifier.fillMaxWidth()) {
                                    Icon(if (directory) Icons.Outlined.Folder else Icons.Outlined.Description, null)
                                    Text(name, Modifier.weight(1f).padding(start = 10.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskProgress(state: UiState, session: SessionInfo, vm: RemoteViewModel, toolsOpen: Boolean,
    tools: () -> Unit, detail: (String, String) -> Unit, awaiting: Boolean) {
    var goal by remember(session.id, state.connected) {
        mutableStateOf<com.gmch.codexremote.engines.codex.ThreadGoal?>(null)
    }
    // Goal metadata is optional. Never hold first paint, polling or model controls for it.
    val ready = state.connected && !state.historyCached && !toolsOpen && !session.archived &&
        session.runtime != "notLoaded"
    LaunchedEffect(ready, session.activeTurnId) {
        if (!ready) return@LaunchedEffect
        delay(500)
        try { goal = vm.operations(session).readGoal() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { goal = null }
    }
    val tasks = remember(state.items, session.activeTurnId) {
        state.items.filter { it.turnId == session.activeTurnId && it.kind in
            setOf("commandExecution", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall", "fileChange") }
    }
    val running = ready && session.runtime == "active" && session.activeTurnId.isNotBlank()
    val activeGoal = goal?.takeIf { it.status == "active" && ready }
    var expanded by remember(session.activeTurnId) { mutableStateOf(false) }
    if ((!running && activeGoal == null) || awaiting || state.stopping) return
    val active = tasks.lastOrNull { processStatusRunning(it.status) }
    val compact = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0 &&
        androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    if (!compact) Surface(onClick = { expanded = true }, shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp).floatPanel()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (running) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            else Icon(Icons.Outlined.Flag, null, Modifier.size(18.dp))
            Text(active?.let(::processRowLabel) ?: activeGoal?.objective ?: "正在执行",
                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
            Text(if (tasks.isEmpty()) "进度" else "${tasks.count { !processStatusRunning(it.status) }}/${tasks.size} 项",
                fontSize = 12.sp)
            Icon(Icons.Outlined.ExpandLess, "任务进度", Modifier.size(18.dp))
        }
    }
    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false }) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp)) {
            item { Text("任务进度", style = MaterialTheme.typography.titleLarge) }
            if (activeGoal != null) item {
                val used = activeGoal.budget?.let { "${activeGoal.tokens}/$it" } ?: "${activeGoal.tokens}"
                ListItem(headlineContent = { Text(activeGoal.objective) },
                    supportingContent = { Text("目标 · $used tokens") },
                    modifier = Modifier.clickable { expanded = false; tools() })
            }
            if (tasks.isEmpty() && running) item { Text("等待开发机返回执行详情…", Modifier.padding(vertical = 20.dp)) }
            items(tasks.asReversed()) { task ->
                ListItem(headlineContent = { Text(processRowLabel(task), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(timelineStatusLabel(task.status)) },
                    trailingContent = { Icon(Icons.Outlined.ChevronRight, "查看输出") },
                    modifier = Modifier.clickable { expanded = false; detail(processRowLabel(task), task.text) })
            }
        }
    }
}
