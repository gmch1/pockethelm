package com.gmch.codexremote

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import com.gmch.codexremote.app.*
import com.gmch.codexremote.engines.*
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
        enableEdgeToEdge()
        engines = builtinEngines(this, lifecycleScope)
        app.bind(engines.runtime, legacyEnvironmentVerifier)
        setContent {
            PocketHelmTheme {
                EngineApp(app, engines)
            }
        }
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
    var newThread by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Pair<String, String>?>(null) }
    var rename by remember { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val chat = state.selected != null && state.tab == 0
    BackHandler(chat) { vm.back() }
    pages.SaveableStateProvider("${state.profile.resumeIdentity}:${if (chat) "chat:${state.selected!!.id}" else "tab:${if (state.tab == 2) 2 else 0}"}") {
        when {
            chat -> key(state.selected!!.id) {
                WorkspaceScaffold(title = state.selected!!.title, subtitle = state.selected!!.project, chat = true,
                    busy = state.busy, back = vm::back, refresh = vm::refresh,
                    overflow = listOf("重命名会话" to { rename = true })) {
                    WorkspaceError(state.error, vm::dismissError) { title, text -> details = title to text }
                    ChatScreen(state, vm) { title, text -> details = title to text }
                }
            }
            state.tab == 2 -> WorkspaceScaffold("连接", tab = state.tab, busy = state.busy, refresh = vm::refresh, selectTab = vm::tab,
                engine = "codex" to app::selectEngine) {
                WorkspaceError(state.error, vm::dismissError) { title, text -> details = title to text }
                ConnectionScreen(environment, EngineConnection(state.connected, state.busy, state.status, state.error, state.challenge, vm.environmentRevision, state.version),
                    app.environment, vm::connect, vm::disconnectManually)
            }
            else -> WorkspaceListPage(engine = "codex", onEngine = app::selectEngine,
                sessions = state.sessions.map { it.workspace(state.sessionsCached || !state.connected) },
                connected = state.connected, busy = state.busy,
                canCreate = state.connected && !state.busy, canOpen = state.connected && !state.busy,
                open = { id -> state.sessions.find { it.id == id }?.let(vm::openThread) }, create = { newThread = true },
                reconnect = vm::connect, refresh = vm::refresh, addProject = null,
                error = state.error, dismissError = vm::dismissError, detail = { title, text -> details = title to text },
                selectTab = vm::tab, more = state.cursor?.takeIf { it.isNotBlank() }?.let { { vm.moreSessions(); Unit } })
        }
    }
    if (newThread) NewThreadDialog(state, onClose = { newThread = false }) { cwd, title -> newThread = false; vm.createThread(cwd, title) }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(state: UiState, vm: RemoteViewModel, detail: (String, String) -> Unit) {
    val session = state.selected!!
    var confirmUncertain by remember { mutableStateOf(false) }
    // Only this thread's approvals render here; other threads keep their cards in state.
    val approvals = state.approvals.filter { it.threadId == session.id }
    var approvalSheet by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        ChatRunHeader(codexAgentRun(state.connected, session.runtime, approvals.size), session.status, state.historyCached, state.connected)
        if (state.recoveryPhase == RecoveryPhase.Restoring) Text("正在恢复会话…", modifier = Modifier.padding(horizontal = 16.dp), fontSize = 12.sp)
        if (approvals.isNotEmpty()) InteractionBanner(approvalLabel(approvals), approvals.size) { approvalSheet = true }
        if (pendingProtectionVisible(state.uncertain != null, state.sending)) Surface(color = Color(0xfffaf0dc)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("上一条消息的接收结果待核对，草稿已保留。刷新会自动核对最近历史和队列。", fontSize = 12.sp)
                Row {
                    TextButton(vm::refresh, enabled = state.connected && !state.busy) { Text("刷新核对") }
                    TextButton({ confirmUncertain = true }) { Text("我已手动核对") }
                }
            }
        }
        if (confirmUncertain) AlertDialog(onDismissRequest = { confirmUncertain = false }, title = { Text("解除待核对状态") },
            text = { Text("确认已检查会话历史和队列。解除后仍保留草稿，由你决定是否再次发送；不会自动重发。") },
            confirmButton = { TextButton({ vm.clearUncertain(); confirmUncertain = false }) { Text("已核对，解除") } },
            dismissButton = { TextButton({ confirmUncertain = false }) { Text("返回") } })
        ChatTimeline(session.id, "Codex", state.items, state.outgoing, state.queue, state.historyCursor != null,
            state.historyLoading, state.historyError, state.connected, state.busy, Modifier.weight(1f),
            history = vm::moreHistory, retry = vm::retryHistory, detail = detail, diff = state.diff,
            removeQueued = vm::deleteQueued, dismissFailed = vm::dismissFailed)
        ExecutionControls(state, vm)
        val pickImage = rememberAttachmentPicker(vm::attachmentScope, vm::addAttachment)
        ChatComposer(state.draft, vm::draft, state.sending,
            state.connected && !state.busy && !state.sending && !state.attachmentsBusy && (state.draft.isNotBlank() || state.attachments.isNotEmpty()) && state.uncertain == null,
            vm::send,
            attachments = state.attachments, attachmentsBusy = state.attachmentsBusy,
            canAttach = !state.attachmentsBusy && state.attachments.size < ImagePolicy.MESSAGE_MAX && !state.sending,
            attach = pickImage,
            removeAttachment = vm::removeAttachment,
            inFlight = session.runtime == "active",
            stop = if (state.connected && !state.busy && session.activeTurnId.isNotBlank()) ({ vm.interrupt() }) else null,
            host = state.profile.host)
    }
    if (approvalSheet && approvals.isNotEmpty()) {
        CodexApprovalSheet(approvals, state.items, state.connected && !state.busy, vm::decide) { approvalSheet = false }
    }
}

private fun approvalLabel(approvals: List<PendingApproval>): String {
    val titles = approvals.map { approvalTitle(it.kind) }.distinct()
    return titles.singleOrNull() ?: "审批"
}

private fun approvalTitle(kind: String) = when (kind) {
    "writeStdin" -> "向运行中进程输入"; "fileChange" -> "文件改动审批"; else -> "命令审批"
}

private val decisionLabels = linkedMapOf("accept" to "允许", "acceptForSession" to "本会话允许", "decline" to "拒绝", "cancel" to "取消本次执行")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CodexApprovalSheet(
    approvals: List<PendingApproval>, items: List<TimelineItem>, enabled: Boolean,
    decide: (PendingApproval, String) -> Unit, onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            approvals.forEach { approval ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(approvalTitle(approval.kind), style = MaterialTheme.typography.titleLarge)
                    if (approval.cwd.isNotBlank()) Text("目录：${approval.cwd}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (approval.kind == "fileChange" && approval.grantRoot.isNotBlank())
                        Text("授权目录：${approval.grantRoot}", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    // Compact by default, expandable in full: never authorize against a clipped command.
                    ApprovalBody(approval, items)
                    when {
                        approval.sent -> Text("已发送，等待服务器确认", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        approval.decisions.isEmpty() -> Text(
                            if (approval.hasObjectDecisions) "该审批包含当前客户端不支持的决策类型（如策略修改），请在原终端处理。"
                            else "该审批没有当前客户端可用的决策选项，请在原终端处理。",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            approval.decisions.forEach { decision ->
                                TextButton({ decide(approval, decision) }, enabled = enabled) {
                                    Text(decisionLabels[decision] ?: decision, color = if (decision == "decline") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

/** Monospace body, collapsed to a few lines by default with an explicit expand toggle.
 *  File changes append the timeline item's own text (same thread only, by itemId). */
@Composable
private fun ApprovalBody(approval: PendingApproval, items: List<TimelineItem>) {
    val itemText = if (approval.kind == "fileChange") items.firstOrNull { it.id == approval.itemId }?.text.orEmpty() else ""
    val body = listOf(approval.body, itemText).filter { it.isNotBlank() }.joinToString("\n\n")
    if (body.isBlank()) return
    var expanded by remember(approval.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
        .clickable { expanded = !expanded }.padding(10.dp)) {
        SelectionContainer {
            Text(body, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis)
        }
        Text(if (expanded) "收起" else "展开完整内容", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UserMessageBar(
    messages: List<ChatRow>, hasMore: Boolean, loading: Boolean, canLoad: Boolean, compact: Boolean,
    onLoadMore: () -> Unit, onJump: (String) -> Unit
) {
    var showMessages by remember { mutableStateOf(false) }
    val latest = messages.lastOrNull()
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable {
                if (latest != null) onJump(latest.id) else showMessages = true
            }.padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp)) {
                if (!compact) Text("你的消息 · 点击定位" + (latest?.let { " · ${messageTime(it.timestampMs)}" } ?: ""), fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                Text(latest?.text?.take(300)?.ifBlank { "查看消息" } ?: "加载更早的消息", fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton({ showMessages = true }, Modifier.size(if (compact) 36.dp else 48.dp)) { Icon(Icons.Outlined.ExpandMore, "选择要跳转的消息") }
        }
    }
    if (showMessages) ModalBottomSheet(onDismissRequest = { showMessages = false }) {
        Text("你的消息", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 20.dp))
        Text("已加载 ${messages.size} 条 · 点击跳转", fontSize = 12.sp, color = Muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(messages.asReversed(), key = { it.id }) { message ->
                Column(Modifier.fillMaxWidth().clickable { showMessages = false; onJump(message.id) }.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(messageTime(message.timestampMs), fontSize = 10.sp, color = Muted)
                    Text(message.text.take(1200).ifBlank { "查看消息" }, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                }
                HorizontalDivider(color = Line)
            }
            if (hasMore) item {
                TextButton(onLoadMore, Modifier.fillMaxWidth(), enabled = canLoad && !loading) {
                    Text(if (loading) "加载中…" else "加载更早的消息")
                }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label, fontSize = 12.sp) }, singleLine = true, shape = RoundedCornerShape(10.dp))
}


@Composable
private fun NewThreadDialog(state: UiState, onClose: () -> Unit, onCreate: (String, String) -> Unit) {
    var path by remember { mutableStateOf(state.projects.firstOrNull() ?: state.profile.root) }
    var title by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text("新建会话") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("${state.profile.name} · YOLO 自动执行", fontSize = 12.sp, color = Green)
            Field("会话名称（可选）", title) { title = it }
            Field("项目绝对路径", path) { path = it }
            state.projects.take(30).forEach { project ->
                Row(Modifier.fillMaxWidth().clickable { path = project }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (path == project) Icons.Outlined.CheckCircle else Icons.Outlined.Folder, null, Modifier.size(18.dp), tint = Green)
                    Text(project.substringAfterLast('/'), Modifier.padding(start = 8.dp), fontSize = 13.sp)
                }
            }
        }
    }, confirmButton = { TextButton({ onCreate(path.trim(), title) }, enabled = path.startsWith('/')) { Text("创建会话") } },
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
