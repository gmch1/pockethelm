package com.gmch.codexremote

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.gmch.codexremote.app.*
import com.gmch.codexremote.engines.*
import com.gmch.codexremote.engines.codex.AccessMode
import com.gmch.codexremote.engines.contract.EngineConnection
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Green = Color(0xff226f50)
private val Paper = Color.White
private val Muted = Color(0xff8a8a8e)
private val Line = Color(0xffe6e6e8)

class MainActivity : ComponentActivity() {
    private val app: AppViewModel by viewModels()
    private lateinit var engines: EngineUiRegistry
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) app.taskTarget.value = TaskAlerts.target(this, intent)
        enableEdgeToEdge()
        engines = builtinEngines(this, lifecycleScope)
        app.bind(engines.runtime, legacyEnvironmentVerifier)
        setContent {
            PocketHelmTheme {
                EngineApp(app, engines)
            }
        }
    }
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        TaskAlerts.target(this, intent)?.let { app.taskTarget.value = it }
    }
    override fun onStart() { super.onStart(); app.start() }
    override fun onStop() { app.stop(); super.onStop() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteApp(vm: RemoteViewModel, app: AppViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val environment by app.environment.state.collectAsStateWithLifecycle()
    var handledPairing by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(environment.pairingCompleted) {
        if (environment.pairingCompleted == 0) handledPairing = 0
        else if (environment.pairingCompleted > handledPairing) {
            handledPairing = environment.pairingCompleted
            vm.tab(0)
        }
    }
    var archives by remember(state.profile.identity) { mutableStateOf(false) }
    if (archives) ArchiveSheet(state, vm) { archives = false }
    var newThread by remember(state.profile.resumeIdentity) { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf<Pair<String, String>?>(null) }
    var rename by remember { mutableStateOf(false) }
    val target by app.taskTarget.collectAsStateWithLifecycle()
    LaunchedEffect(target, state.foreground, state.busy) {
        val route = target ?: return@LaunchedEffect
        if (!state.foreground || state.busy) return@LaunchedEffect
        if (app.taskTarget.compareAndSet(route, null)) {
            archives = false; newThread = null; details = null; rename = false
            vm.openAlert(route)
        }
    }
    val pages = rememberSaveableStateHolder()
    val chat = state.selected != null && state.tab == 0
    BackHandler(chat) { vm.back() }
    pages.SaveableStateProvider("${state.profile.resumeIdentity}:${if (chat) "chat:${state.selected!!.id}" else "tab:${if (state.tab == 2) 2 else 0}"}") {
        when {
            chat -> key(state.selected!!.id) {
                ConversationScene(state, vm, rename = { rename = true },
                    create = { newThread = creationDirectory(state.selected!!.cwd, state.profile.root) }) { title, text -> details = title to text }
            }
            state.tab == 2 -> WorkspaceScaffold("连接", tab = state.tab, busy = state.busy, refresh = vm::refresh, selectTab = vm::tab,
                engine = "codex" to app::selectEngine) {
                WorkspaceError(state.error, vm::dismissError) { title, text -> details = title to text }
                ConnectionScreen(environment, EngineConnection(state.connected, state.busy, state.status, state.error, state.challenge, vm.environmentRevision, state.version),
                    app.environment, vm::connect, vm::disconnectManually, state.useHost, vm::selectHost)
            }
            else -> WorkspaceListPage(engine = "codex", onEngine = app::selectEngine,
                sessions = state.directory(),
                connected = state.connected, busy = state.busy,
                canCreate = state.connected && !state.busy, canOpen = !state.busy,
                open = { id -> state.sessions.find { it.id == id }?.let(vm::openThread) }, create = { newThread = creationDirectory(it, state.profile.root) },
                reconnect = vm::connect, refresh = vm::refreshSessions, addProject = null,
                error = state.error, dismissError = vm::dismissError, detail = { title, text -> details = title to text },
                selectTab = vm::tab, more = state.cursor?.takeIf { it.isNotBlank() }?.let { { vm.moreSessions(); Unit } },
                archives = { archives = true }, remote = remember(vm, vm.connectionRevision) { CodexSearch(vm::searchSessions, vm::openThread) }) {
                if (!state.connected && (state.busy || state.status.contains("重试")))
                    Text(state.status, Modifier.padding(horizontal = 16.dp), fontSize = 13.sp)
                val pending = state.pendingThreadIds()
                if (pending.isNotEmpty()) {
                    var expanded by remember { mutableStateOf(false) }
                    InteractionBanner("查看全部待处理会话", pending.size) { expanded = true }
                    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false }) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                            items(pending.toList(), key = { it }) { id ->
                                TextButton({ expanded = false; vm.openPending(id) }, Modifier.fillMaxWidth()) {
                                    Text((state.sessions.find { it.id == id }?.title ?: "会话 ${id.takeLast(8)}") + if (id in state.blockedQueues) " · 队列待处理" else "")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    newThread?.let { initial ->
        NewThreadDialog(state, initial, vm::refreshProjects, onClose = { newThread = null }) { cwd, title, mode ->
            newThread = null
            vm.createThread(cwd, title, mode)
        }
    }
    if (rename) {
        var value by remember { mutableStateOf(state.selected?.title.orEmpty()) }
        AlertDialog(onDismissRequest = { rename = false }, title = { Text("重命名会话") }, text = {
            OutlinedTextField(value, { value = it }, label = { Text("名称") }, singleLine = true)
        }, confirmButton = { TextButton({ vm.rename(value); rename = false }, enabled = value.isNotBlank()) { Text("保存") } },
            dismissButton = { TextButton({ rename = false }) { Text("取消") } })
    }
    details?.let { (title, text) ->
        ModalBottomSheet(onDismissRequest = { details = null }, containerColor = Paper) {
            Column(Modifier.fillMaxWidth().padding(20.dp).verticalScroll(rememberScrollState())) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(16.dp))
                SelectionContainer { Text(text.ifBlank { "暂无内容" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

internal fun approvalLabel(approvals: List<PendingApproval>): String {
    val titles = approvals.map { approvalTitle(it.kind) }.distinct()
    return titles.singleOrNull() ?: "审批"
}

private fun approvalTitle(kind: String) = when (kind) {
    "writeStdin" -> "向运行中进程输入"; "fileChange" -> "文件改动审批"; else -> "命令审批"
}

private val decisionLabels = linkedMapOf("accept" to "允许", "acceptForSession" to "本会话允许", "decline" to "拒绝", "cancel" to "取消本次执行")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CodexApprovalSheet(
    approvals: List<PendingApproval>, state: UiState,
    decide: (PendingApproval, String, TimelineItem?) -> Unit, readFull: suspend (TimelineItem) -> String, onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            approvals.forEach { approval ->
                key(approval.key) { ApprovalCard(approval, state, decide, readFull) }
            }
        }
    }
}

@Composable
internal fun ApprovalCard(approval: PendingApproval, state: UiState,
    decide: (PendingApproval, String, TimelineItem?) -> Unit, readFull: suspend (TimelineItem) -> String) {
    Surface(shape = RoundedCornerShape(20.dp), color = Color.White.copy(.82f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xffeddbbd))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Shield, null, Modifier.size(18.dp), tint = Color(0xff995800))
                Spacer(Modifier.width(6.dp))
                Text(when (approval.kind) {
                    "fileChange" -> "允许修改这些文件吗？"
                    "command" -> "允许运行这条命令吗？"
                    else -> approvalTitle(approval.kind)
                }, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            }
            if (approval.cwd.isNotBlank()) Text("目录：${approval.cwd}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (approval.kind == "fileChange" && approval.grantRoot.isNotBlank())
                Text("授权目录：${approval.grantRoot}", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            // Compact by default, expandable in full: never authorize against a clipped command.
            val matched = approval.patch(state.items).takeIf { state.patchReady }
            val syncing = approval.kind == "fileChange" && !state.patchReady
            var reviewed by remember(approval, matched) { mutableStateOf<TimelineItem?>(null) }
            if (syncing) {
                Text("会话尚未同步，请同步后再批准文件改动。", color = MaterialTheme.colorScheme.error)
            } else key(approval, matched) {
                ApprovalBody(approval, matched, readFull) { reviewed = matched }
            }
            val displayed = matched?.takeIf { it.originalLength == 0 && it.files.none { file -> file.truncated } } ?: reviewed
            when {
                approval.sent -> Text("已发送，等待服务器确认", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                approval.decisions.isEmpty() -> Text(
                    if (approval.hasObjectDecisions) "该审批包含当前客户端不支持的决策类型（如策略修改），请在原终端处理。"
                    else "该审批没有当前客户端可用的决策选项，请在原终端处理。",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                else -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (value in listOf("decline","accept")) if (value in approval.decisions) {
                            val enabled = approval.canDecide(value, state, displayed)
                            val answer = { decide(approval, value, displayed) }
                            if (value == "accept") Button(answer, Modifier.weight(1f), enabled = enabled) { Text("允许") }
                            else OutlinedButton(answer, Modifier.weight(1f), enabled = enabled) { Text("拒绝") }
                        }
                    }
                    for (value in approval.decisions.filterNot { it in listOf("decline","accept") }) {
                        TextButton({ decide(approval, value, displayed) }, Modifier.fillMaxWidth(),
                            enabled = approval.canDecide(value, state, displayed)) { Text(decisionLabels[value] ?: value) }
                    }
                }
            }
        }
    }
}

/** Monospace body, collapsed to a few lines by default with an explicit expand toggle.
 *  File changes append the timeline item's own text (same thread only, by itemId). */
@Composable
private fun ApprovalBody(approval: PendingApproval, matched: TimelineItem?, readFull: suspend (TimelineItem) -> String, onRead: () -> Unit) {
    if (approval.kind == "fileChange" && matched == null)
        Text("尚未取得对应改动，请刷新会话或在电脑上审批。", color = MaterialTheme.colorScheme.error)
    var loadedFull by remember(approval.key, matched) { mutableStateOf<String?>(null) }
    var loadingFull by remember(approval.key) { mutableStateOf(false) }
    var loadError by remember(approval.key, matched) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val itemText = loadedFull ?: matched?.text.orEmpty()
    val truncated = matched != null && (matched.originalLength > 0 || matched.files.any { it.truncated }) && loadedFull == null
    val body = listOf(approval.body, itemText).filter { it.isNotBlank() }.joinToString("\n\n")
    if (body.isBlank()) return
    var expanded by remember(approval.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
        .clickable { expanded = !expanded }.padding(10.dp)) {
        SelectionContainer {
            Text(body, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis)
        }
        if (truncated) {
            Text("当前改动预览已截断，请先读取完整内容再确认。", fontSize = 11.sp,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
            TextButton({
                if (loadingFull) return@TextButton
                loadingFull = true; loadError = null
                scope.launch {
                    try {
                        loadedFull = readFull(matched).also { check(it.isNotBlank()) }
                        onRead()
                        expanded = true
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { loadError = e.message ?: "读取完整改动失败" }
                    finally { loadingFull = false }
                }
            }, enabled = !loadingFull) { Text(if (loadingFull) "正在读取完整改动…" else "读取完整改动") }
            loadError?.let { Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error) }
        }
        Text(if (expanded) "收起" else "展开完整内容", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UserMessageBar(
    messages: List<ChatRow>, hasMore: Boolean, loading: Boolean, canLoad: Boolean, compact: Boolean,
    onLoadMore: () -> Unit, onJump: (String) -> Unit, failed: Boolean = false,
    directoryOnly: Boolean = false, closeDirectory: () -> Unit = {}
) {
    var showMessages by remember { mutableStateOf(false) }
    val latest = messages.lastOrNull()
    if (!directoryOnly && latest != null) Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable {
                onJump(latest.id)
            }.padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp)) {
                if (!compact) Text("你的消息 · 点击定位 · ${messageTime(latest.timestampMs)}", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                Text(latest.summary.take(300).ifBlank { "查看消息" }, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton({ showMessages = true }, Modifier.size(if (compact) 36.dp else 48.dp)) { Icon(Icons.Outlined.ExpandMore, "选择要跳转的消息") }
        }
    }
    if (showMessages || directoryOnly) ModalBottomSheet(onDismissRequest = { showMessages = false; closeDirectory() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(if (directoryOnly) "对话目录" else "你的消息", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 20.dp))
        val list = rememberLazyListState()
        var query by remember { mutableStateOf("") }
        if (directoryOnly) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
            placeholder = { Text("查找已加载的消息和回复") }, singleLine = true, shape = RoundedCornerShape(22.dp))
        val results = remember(messages,query) {
            messages.asReversed().filter { it.summary.contains(query.trim(),ignoreCase = true) }
        }
        LaunchedEffect(query) { if (results.isNotEmpty()) list.scrollToItem(0) }
        Text(if (results.isEmpty()) "没有匹配的消息" else "点一条消息跳到原文", fontSize = 12.sp, color = Muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
            items(results, key = { it.key }) { message ->
                Column(Modifier.fillMaxWidth().clickable { showMessages = false; closeDirectory(); onJump(message.id) }.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text((if (!directoryOnly) "" else if (message.isUserRow) "你 · " else "Codex · ") +
                        messageTime(message.timestampMs), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    Text(message.summary.take(1200).ifBlank { "查看消息" }, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                }
                HorizontalDivider(color = Line)
            }
        }
        if (hasMore && query.isNotBlank()) TextButton(onLoadMore, enabled = canLoad && !loading) { Text("加载更早消息") }
        else if (hasMore) EarlierMessages(list, atStart = false, enabled = canLoad,
            loading = loading, failed = failed, load = onLoadMore)
    }
}

@Composable
private fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label, fontSize = 12.sp) }, singleLine = true, shape = RoundedCornerShape(10.dp))
}


@Composable
private fun NewThreadDialog(state: UiState, initial: String, refresh: () -> Unit, onClose: () -> Unit, onCreate: (String, String, AccessMode) -> Unit) {
    var mode by remember { mutableStateOf(AccessMode.Full) }
    var choose by remember { mutableStateOf(false) }
    var path by remember(initial) { mutableStateOf(initial) }
    var filter by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text("新建会话") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(state.profile.name, fontSize = 12.sp, color = Green)
            Box {
                OutlinedButton({ choose = true }) { Text("执行权限 · ${mode.label}") }
                DropdownMenu(choose, { choose = false }) {
                    AccessMode.entries.forEach { option ->
                        DropdownMenuItem({ Text(option.label) }, { mode = option; choose = false })
                    }
                }
            }
            Field("会话名称（可选）", title) { title = it }
            Field("项目绝对路径", path) { path = it }
            if (state.projectsError != null) TextButton(refresh) { Text("项目列表未更新，点此重试") }
            if (state.projects.size > 10) Field("查找项目", filter) { filter = it }
            state.projects.filter { it.contains(filter.trim(), ignoreCase = true) }.forEach { project ->
                Row(Modifier.fillMaxWidth().clickable { path = project }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (path == project) Icons.Outlined.CheckCircle else Icons.Outlined.Folder, null, Modifier.size(18.dp), tint = Green)
                    Text(project.substringAfterLast('/'), Modifier.padding(start = 8.dp), fontSize = 13.sp)
                }
            }
        }
    }, confirmButton = { TextButton({ onCreate(path.trim(), title, mode) }, enabled = path.startsWith('/')) { Text("创建会话") } },
        dismissButton = { TextButton(onClose) { Text("取消") } })
}

@Composable
private fun EmptyState(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Outlined.Terminal, null, tint = Muted, modifier = Modifier.size(32.dp))
        Text(title, fontWeight = FontWeight.Medium)
        Text(subtitle, fontSize = 12.sp, color = Muted)
    }
}

@Composable
private fun LoadingState(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Green)
        Text(title, fontWeight = FontWeight.Medium)
        Text(subtitle, fontSize = 12.sp, color = Muted)
    }
}
private fun formatTime(seconds: Long) = if (seconds <= 0) "" else SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(seconds * 1000))
private fun syncTime(millis: Long) = if (millis <= 0) "待刷新" else SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(millis))
