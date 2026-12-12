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
    var permissionSheet by remember { mutableStateOf(false) }
    var acknowledge by remember { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val openWeb = rememberDshWeb(vm, environment.environment.profile.identity)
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
            busy = state.busy, back = vm::back, refresh = vm::refresh,
            overflow = buildList {
                val id = state.runningCommands[state.selected!!.id]
                if (state.promptInFlight && state.connected && !state.sending && id != null && id !in state.stoppingCommands) {
                    add("停止执行" to { vm.stop(id); Unit })
                }
                add("打开网页版" to { openWeb(false) })
                add("设置网页地址" to { openWeb(true) })
                add("引擎信息" to { showVersion = true })
            }) {
            WorkspaceError(state.error, vm::dismissError) { title, text -> detail = title to text }
            pages.SaveableStateProvider("chat:${state.selected!!.id}") {
                Column(Modifier.fillMaxSize()) {
                    val problem = state.links[state.selected?.id]?.problem
                    if (state.sessionReady || !state.connected) {
                        ChatRunHeader(dshAgentRun(state.connected, state.promptInFlight, state.permission?.sessionId == state.selected?.id),
                            if (state.promptInFlight) "执行中" else "空闲", false, state.connected)
                    } else if (state.selectedPhase == DshSessionPhase.Failed) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text((problem ?: DshOpenProblem.Other).explanation, fontSize = 14.sp)
                            if (state.items.isNotEmpty()) Text("以下是上次保存在手机上的消息。", fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                FilledTonalButton({ openWeb(false) }) { Text("打开网页版") }
                                TextButton(vm::retryAttach) { Text("再试一次") }
                            }
                        }
                    } else Text("正在打开会话，你可以先写消息。", fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    if (state.historyHint && state.sessionReady)
                        Text("只显示这台手机收到的消息。离线期间可能有遗漏。点按关闭。", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .clickable { vm.dismissHistoryHint() })
                    val openPermission = state.permission?.takeIf { it.sessionId == state.selected?.id }
                    if (openPermission != null) InteractionBanner("权限请求", state.permissions.count { it.sessionId == state.selected?.id }) { permissionSheet = true }
                    else if (state.permission != null) Text("其他会话有 ${state.permissions.size} 条待应答的权限请求，打开对应会话处理。", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                    if (state.outgoing.any { it.state == OutgoingState.UNCERTAIN }) Surface(color = MaterialTheme.colorScheme.errorContainer) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                            Text("有消息可能已经发出。请先查看聊天记录，避免重复发送。",
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton({ acknowledge = true }, enabled = !state.busy) { Text("我已检查") }
                        }
                    }
                    if (state.notice.isNotBlank()) Text(state.notice, fontSize = 11.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp))
                    if (!state.sessionReady && state.items.isEmpty() && state.outgoing.isEmpty() && state.queue.isEmpty())
                        Spacer(Modifier.weight(1f))
                    else ChatTimeline("DeepSeek", state.items, state.outgoing, state.queue,
                        hasMore = false, loading = false, error = null, connected = state.connected, busy = state.busy,
                        modifier = Modifier.weight(1f), history = {}, retry = vm::retryAttach,
                        detail = { title, text -> detail = title to text },
                        foldProcesses = true, queueLabel = "本机等待", removeQueued = vm::removeQueued,
                        promoteQueued = if (state.sessionReady) vm::promoteQueued else null,
                        dismissFailed = vm::dismissFailed, acknowledge = vm::acknowledgeUncertain)
                    val settings = dshComposerSettings(state.config,
                        state.sessionReady && !state.busy && !state.configBusy) { id, value -> vm.setConfig(id, value) }
                    if (settings.isNotEmpty()) ComposerSettingsChip(settings)
                    val commandId = state.runningCommands[state.selected!!.id]
                    ChatComposer(state.draft, vm::draft, state.sending,
                        state.sessionReady && !state.busy && !state.sending && state.draft.isNotBlank() && state.outgoing.none { it.state == OutgoingState.UNCERTAIN },
                        vm::send,
                        inFlight = state.promptInFlight,
                        stop = if (state.connected && !state.sending && commandId != null) ({ vm.stop(commandId) }) else null,
                        stopping = commandId != null && commandId in state.stoppingCommands,
                        connected = state.connected, loading = false,
                        draftOnly = !state.sessionReady,
                        pending = state.outgoing.any { it.state == OutgoingState.UNCERTAIN },
                        queueHint = "发送后排队")
                }
            }
        }
        else -> pages.SaveableStateProvider("tab:0") {
            val directory = state.visibleSessions
            val repeated = directory.groupingBy { it.cwd }.eachCount()
            WorkspaceListPage(engine = "dsh", onEngine = app::selectEngine,
                sessions = directory.map { row ->
                    val status = when {
                        state.permissions.any { it.sessionId == row.id } -> "等你确认"
                        state.links[row.id]?.problem == DshOpenProblem.InUse -> "其他地方正在用"
                        row.id in state.runningSessions -> "执行中"
                        row.id in state.queuedSessions -> "手机上有待发消息"
                        else -> ""
                    }
                    WorkspaceSession(row.id, if ((repeated[row.cwd] ?: 0) > 1) "${row.title} · ${row.id.takeLast(6)}" else row.title,
                        row.cwd, row.cwd, status, 0, row.cwd,
                        running = row.id in state.runningSessions, priority = when (status) {
                            "等你确认" -> 3
                            "执行中" -> 2
                            "手机上有待发消息" -> 1
                            else -> 0
                        })
                },
                connected = state.connected, busy = state.busy,
                canCreate = state.connected && !state.busy, canOpen = state.connected && !state.busy,
                open = { id -> tab = 0; directory.find { it.id == id }?.let(vm::open) },
                create = { newSession = true },
                reconnect = vm::connect, refresh = vm::refreshSessions, addProject = null,
                error = state.error, dismissError = vm::dismissError,
                detail = { title, text -> detail = title to text }, selectTab = { tab = it },
                more = state.sessionCursor?.let { { vm.moreSessions(); Unit } }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ openWeb(false) }) { Text("打开网页版") }
                    TextButton({ openWeb(true) }) { Text("设置网页地址") }
                }
            }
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
    if (permissionSheet && state.permission != null && state.permission?.sessionId == state.selected?.id) {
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
                        TextButton({ vm.answerPermission(option.optionId, permission); permissionSheet = false }, enabled = state.connected && !state.busy) {
                            Text(dshPermissionLabel(option),
                                color = if (option.optionId == "reject-once") MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary)
                        }
                    } else {
                        Text(dshPermissionLabel(option) + "（当前版本不支持在 App 内应答）",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton({ vm.dismissPermission(permission); permissionSheet = false }, enabled = state.connected && !state.busy) {
                    Text("取消本次请求（不视为拒绝）", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (acknowledge) AlertDialog(onDismissRequest = { acknowledge = false }, title = { Text("已检查过聊天记录吗？") },
        text = { Text("确认后会移除这些待确认记录，不会重发消息。") },
        confirmButton = { TextButton({ vm.acknowledgeAllUncertain(); acknowledge = false }) { Text("确认并继续") } },
        dismissButton = { TextButton({ acknowledge = false }) { Text("返回") } })
    if (showVersion) AlertDialog(onDismissRequest = { showVersion = false }, title = { Text("引擎信息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("DeepSeek Harness · ACP v1")
                Text("每次只能处理一条消息，其他消息会排队。离线期间的内容可能看不到。", fontSize = 12.sp)
                Text("手机端暂时只能发送文字。", fontSize = 12.sp)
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

/**
 * Composer chip menu entries (Codex 式模型/力度菜单): one flat list with group headers,
 * checkmark on the current value; choose writes through setConfigOption immediately.
 */
private fun dshComposerSettings(config: List<DshConfigOption>, enabled: Boolean,
    choose: (String, String) -> Unit): List<ComposerSetting> =
    config.filter { it.id == "model" || it.id == "reasoning_effort" }.flatMap { option ->
        option.groups.flatMap { group ->
            group.choices.map { choice ->
                ComposerSetting(
                    group = when (option.id) {
                        "reasoning_effort" -> "推理强度"
                        else -> group.name.ifBlank { "模型" }
                    },
                    value = choice.value, label = choice.label,
                    current = choice.value == option.currentValue, enabled = enabled,
                    choose = { choose(option.id, choice.value) })
            }
        }
    }

private fun dshPermissionLabel(option: com.gmch.codexremote.engines.dsh.DshPermissionOption): String = when (option.optionId) {
    "allow-once" -> "允许一次"
    "reject-once" -> "拒绝"
    else -> option.name.ifBlank { option.optionId }
}
