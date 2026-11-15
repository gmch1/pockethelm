package com.gmch.codexremote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmch.codexremote.app.AppViewModel
import com.gmch.codexremote.app.ConnectionScreen
import com.gmch.codexremote.engines.contract.EngineConnection
import com.gmch.codexremote.engines.dsh.DshConfigOption

/**
 * dsh engine screen: flat session list (no time column — the engine has none), chat
 * with the live ACP timeline, per-session model settings and the permission card.
 * Cut down from ZcodeScreen per the P2 design: no quota, rename, browser, steer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshScreen(vm: DshViewModel, app: AppViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val environment by app.environment.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var newSession by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showVersion by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var permissionSheet by remember { mutableStateOf(false) }
    var acknowledge by remember { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val chat = state.selected != null && tab == 0
    BackHandler(chat) { vm.back() }
    when {
        tab == 2 -> WorkspaceScaffold("连接", chat = false, tab = tab, busy = state.busy || environment.busy,
            refresh = vm::refresh, selectTab = { tab = it }, engine = "dsh" to app::selectEngine) {
            WorkspaceError(state.error, vm::dismissError) { title, text -> detail = title to text }
            pages.SaveableStateProvider("tab:2") {
                ConnectionScreen(environment, EngineConnection(state.connected, state.busy,
                    if (state.connected) "DeepSeek · 已连接" else "DeepSeek · 未连接", state.error, state.challenge, vm.environmentRevision),
                    app.environment, vm::connect, vm::disconnectManually)
            }
        }
        chat -> WorkspaceScaffold(state.selected!!.title, state.selected!!.cwd, chat = true,
            busy = state.busy, back = vm::back, refresh = vm::refresh) {
            WorkspaceError(state.error, vm::dismissError) { title, text -> detail = title to text }
            pages.SaveableStateProvider("chat:${state.selected!!.id}") {
                Column(Modifier.fillMaxSize()) {
                    ChatRunHeader(dshAgentRun(state.connected, state.promptInFlight, state.permission != null),
                        if (state.promptInFlight) "执行中" else "空闲", false, state.connected,
                        state.promptInFlight, state.connected && !state.busy && state.promptInFlight, vm::stop)
                    if (state.historyHint)
                        Text("该引擎不回放历史：仅显示本次连接后的新活动。点击关闭", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .clickable { vm.dismissHistoryHint() })
                    val openPermission = state.permission?.takeIf { it.sessionId == state.selected?.id }
                    if (openPermission != null) InteractionBanner("权限请求", 1) { permissionSheet = true }
                    else if (state.permission != null) Text("另一会话有待应答的权限请求，打开该会话处理。", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                    if (state.outgoing.any { it.state == OutgoingState.UNCERTAIN }) Surface(color = MaterialTheme.colorScheme.errorContainer) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                            Text("有消息结果待确认，核对后解除；不会自动重发。",
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton({ acknowledge = true }, enabled = !state.busy) { Text("我已核对，解除待确认") }
                        }
                    }
                    if (state.notice.isNotBlank()) Text(state.notice, fontSize = 11.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp))
                    ChatTimeline(state.selected!!.id, "DeepSeek", state.items, state.outgoing, state.queue,
                        hasMore = false, loading = false, error = null, connected = state.connected, busy = state.busy,
                        modifier = Modifier.weight(1f), history = {}, retry = vm::retryAttach,
                        detail = { title, text -> detail = title to text },
                        removeQueued = vm::removeQueued, promoteQueued = vm::promoteQueued,
                        dismissFailed = vm::dismissFailed)
                    ChatSettingsBar(dshSettingsSummary(state.config),
                        state.agentVersion.ifBlank { "版本" }, { settings = true }, { showVersion = true })
                    ChatComposer(state.draft, vm::draft, state.sending,
                        state.connected && !state.busy && !state.sending && state.draft.isNotBlank(),
                        vm::send)
                }
            }
        }
        else -> pages.SaveableStateProvider("tab:0") {
            WorkspaceListPage(engine = "dsh", onEngine = app::selectEngine,
                sessions = state.sessions.map {
                    WorkspaceSession(it.id, it.title, it.cwd, it.title,
                        if (it.id in state.queuedSessions) "有本地排队" else "", 0, it.cwd)
                },
                connected = state.connected, busy = state.busy,
                canCreate = state.connected && !state.busy, canOpen = state.connected && !state.busy,
                open = { id -> tab = 0; state.sessions.find { it.id == id }?.let(vm::open) },
                create = { newSession = true },
                reconnect = vm::connect, refresh = vm::refresh, addProject = null,
                error = state.error, dismissError = vm::dismissError,
                detail = { title, text -> detail = title to text }, selectTab = { tab = it },
                more = state.sessionCursor?.let { { vm.moreSessions(); Unit } })
        }
    }
    if (newSession) {
        var path by remember { mutableStateOf(vm.recentPaths().firstOrNull().orEmpty()) }
        val recent = remember { vm.recentPaths() }
        AlertDialog(onDismissRequest = { newSession = false }, title = { Text("新建会话") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("输入开发机上的绝对路径；目录需已存在。", fontSize = 12.sp)
                OutlinedTextField(path, { path = it }, Modifier.fillMaxWidth(), label = { Text("工作目录（绝对路径）") }, singleLine = true)
                recent.forEach { entry ->
                    TextButton({ path = entry }, Modifier.fillMaxWidth()) { Text(entry) }
                }
            }
        }, confirmButton = { TextButton({ vm.create(path); newSession = false }, enabled = path.trim().startsWith('/')) { Text("创建") } },
            dismissButton = { TextButton({ newSession = false }) { Text("取消") } })
    }
    if (settings && state.selected != null) {
        ModalBottomSheet(onDismissRequest = { settings = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("模型与推理", style = MaterialTheme.typography.titleLarge)
                DshConfigControls(state, vm)
                Text("切换立即写入会话，下次发送生效。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (permissionSheet && state.permission?.sessionId == state.selected?.id) {
        val permission = state.permission!!
        ModalBottomSheet(onDismissRequest = { permissionSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("权限请求", style = MaterialTheme.typography.titleLarge)
                Text("该请求只应用一次；没有\"总是允许\"。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                permission.options.forEach { option ->
                    // R16: only the two once-only options are answerable; anything else the
                    // engine may add later stays visible but read-only.
                    if (option.optionId in setOf("allow-once", "reject-once")) {
                        TextButton({ vm.answerPermission(option.optionId); permissionSheet = false }, enabled = state.connected && !state.busy) {
                            Text(dshPermissionLabel(option),
                                color = if (option.optionId == "reject-once") MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary)
                        }
                    } else {
                        Text(dshPermissionLabel(option) + "（当前版本不支持在 App 内应答）",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton({ vm.dismissPermission(); permissionSheet = false }, enabled = state.connected && !state.busy) {
                    Text("取消本次请求（不视为拒绝）", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (acknowledge) AlertDialog(onDismissRequest = { acknowledge = false }, title = { Text("解除待确认") },
        text = { Text("确认已在会话中核对实际结果。解除后不会自动重发；记录将从此列表移除。") },
        confirmButton = { TextButton({ vm.acknowledgeAllUncertain(); acknowledge = false }) { Text("已核对，解除") } },
        dismissButton = { TextButton({ acknowledge = false }) { Text("返回") } })
    if (showVersion) AlertDialog(onDismissRequest = { showVersion = false }, title = { Text("引擎信息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("dsh ACP" + if (state.agentVersion.isBlank()) "" else " · ${state.agentVersion}")
                Text("协议版本 1 · 每会话单在途任务 · 历史不回放", fontSize = 12.sp)
                Text("图片输入能力：${if (state.imagePrompt) "已通告（发送为二期）" else "未通告"}", fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton({ showVersion = false }) { Text("关闭") } })
    detail?.let { (title, text) ->
        ModalBottomSheet(onDismissRequest = { detail = null }) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState())) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                SelectionContainer { Text(text, modifier = Modifier.padding(vertical = 16.dp)) }
            }
        }
    }
}

private fun dshAgentRun(connected: Boolean, inFlight: Boolean, pendingPermission: Boolean): AgentRun = when {
    !connected -> AgentRun.Offline
    pendingPermission -> AgentRun.WaitingInteraction
    inFlight -> AgentRun.Running
    else -> AgentRun.Idle
}

private fun dshSettingsSummary(config: List<DshConfigOption>): String {
    if (config.isEmpty()) return "打开会话后可切换模型"
    val model = config.find { it.id == "model" }
    val effort = config.find { it.id == "reasoning_effort" }
    val modelName = model?.find(model.currentValue)?.let { it.label }
        ?: model?.currentValue?.take(40).orEmpty().ifBlank { "模型" }
    val effortLabel = effort?.find(effort.currentValue)?.let { it.label }.orEmpty()
    return listOf(modelName, effortLabel.takeIf { it.isNotBlank() && it != "Provider default" }).filterNotNull().joinToString(" · ")
}

private fun dshPermissionLabel(option: com.gmch.codexremote.engines.dsh.DshPermissionOption): String = when (option.optionId) {
    "allow-once" -> "允许一次"
    "reject-once" -> "拒绝"
    else -> option.name.ifBlank { option.optionId }
}

@Composable
private fun DshConfigControls(state: DshState, vm: DshViewModel) {
    val enabled = state.connected && !state.busy && !state.configBusy
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in state.config) when (option.id) {
            "model" -> option.groups.forEach { group ->
                DshChoice(group.name.ifBlank { "模型" }, enabled, option.currentValue,
                    group.choices.map { it.value to it.label }) { value -> vm.setConfig(option.id, value) }
            }
            "reasoning_effort" -> {
                val choices = option.groups.flatMap { it.choices }
                DshChoice("推理强度", enabled, option.currentValue, choices.map { it.value to it.label }) { value ->
                    vm.setConfig(option.id, value)
                }
            }
        }
        if (state.config.isEmpty()) Text("会话配置尚未加载；重新打开会话或刷新。", fontSize = 12.sp)
    }
}

@Composable
private fun DshChoice(label: String, enabled: Boolean, current: String, options: List<Pair<String, String>>, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AssistChip({ expanded = true }, label = {
            val title = options.firstOrNull { it.first == current }?.second ?: current.ifBlank { label }
            Text("$label · $title", Modifier.widthIn(max = 260.dp), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }, enabled = enabled && options.isNotEmpty())
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { (value, title) -> DropdownMenuItem(text = { Text(title) }, onClick = { expanded = false; choose(value) }) }
        }
    }
}
