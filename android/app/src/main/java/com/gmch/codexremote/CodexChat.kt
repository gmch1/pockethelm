package com.gmch.codexremote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A single visible thread. Stop/approval readiness does not depend on the composer or on reads. */
@Composable
internal fun CodexChat(state: UiState, vm: RemoteViewModel, rename: () -> Unit, detail: (String, String) -> Unit) {
    val session = state.selected ?: return
    val prompts = state.prompts.filter { it.threadId == session.id }
    val approvals = state.approvals.filter { it.threadId == session.id }
    val colors = MaterialTheme.colorScheme
    val context = androidx.compose.ui.platform.LocalContext.current
    val pet = remember { context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE).getBoolean("pet", false) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var tools by remember { mutableStateOf(false) }
    if (tools) CodexTools(vm, state, session) { tools = false }
    var review by remember { mutableStateOf(false) }
    if (review) ReviewSheet(state, vm) { review = false }
    var archive by remember { mutableStateOf(false) }
    if (archive) AlertDialog(onDismissRequest = { archive = false },
        title = { Text("归档此会话？") }, text = { Text("会话将从开发机的普通列表移除，草稿保留。可以在列表菜单恢复。") },
        confirmButton = { TextButton({ archive = false; vm.archive(session.id) }) { Text("归档") } },
        dismissButton = { TextButton({ archive = false }) { Text("取消") } })
    var menu by remember { mutableStateOf(false) }
    var approvalSheet by remember { mutableStateOf(false) }
    var confirmId by remember { mutableStateOf<String?>(null) }
    val status = when {
        !state.connected -> "离线"
        prompts.any { !it.sent } -> "等待输入"
        approvals.isNotEmpty() -> "待应答"
        session.waitingForInput || session.waitingForApproval -> session.status
        state.uncertain != null && !state.sending -> "待核对"
        state.stopping -> "停止中"
        else -> session.status
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircleIconButton(vm::back, Icons.AutoMirrored.Outlined.ArrowBack, "返回会话")
            Column(Modifier.weight(1f)) {
                Text(session.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text((if (state.modelSettings?.planMode == true) "计划模式" else "Codex") + "  /  ${session.project}", color = colors.onSurfaceVariant, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (pet) Icon(if (session.runtime == "active") Icons.Outlined.Pets else Icons.Outlined.Bedtime,
                "状态小伙伴 · $status", Modifier.size(18.dp), tint = if (state.connected) colors.primary else colors.outline)
            Surface(shape = CircleShape, color = if (state.connected) colors.primaryContainer else colors.surfaceVariant) {
                Text(status, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), fontSize = 12.sp,
                    color = if (state.connected) colors.onPrimaryContainer else colors.onSurfaceVariant)
            }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Outlined.MoreVert, "更多") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(if (state.connected) "刷新" else "重新连接") }, { menu = false; vm.refresh() })
                    DropdownMenuItem({ Text(if (session.id in state.pins) "取消本机置顶" else "在本机置顶") },
                        { menu = false; vm.togglePin(session.id) })
                    if (session.runtime == "active" && session.activeTurnId.isNotBlank()) {
                        DropdownMenuItem({ Text("停止执行") }, { menu = false; vm.interrupt(session) },
                            enabled = state.connected && !state.stopping && !state.historyCached)
                    }
                    DropdownMenuItem({ Text(if (state.preferQueue) "运行时默认立即发送" else "运行时默认排队") },
                        { menu = false; vm.toggleFollowUp() })
                    DropdownMenuItem({ Text("复制会话 ID") },
                        { menu = false; clipboard.setText(androidx.compose.ui.text.AnnotatedString(session.id)) })
                    if (session.readRevision.isNotBlank()) DropdownMenuItem({ Text(if (session.unread) "标为已读" else "标为未读") },
                        { menu = false; vm.changeReadState(session) }, enabled = state.connected && !state.busy)
                    DropdownMenuItem({ Text(if (session.archived) "恢复会话" else "归档会话") }, {
                        menu = false
                        if (session.archived) vm.unarchive(session.id) else archive = true
                    }, enabled = state.connected && !state.busy && session.runtime != "active")
                    DropdownMenuItem({ Text("重命名会话") }, { menu = false; rename() }, enabled = state.connected)
                    DropdownMenuItem({ Text("会话工具 · 权限与目标") }, { menu = false; tools = true })
                    DropdownMenuItem({ Text("按文件审阅修改") }, { menu = false; review = true })
                    if (state.previousDiffs.isNotEmpty()) DropdownMenuItem({ Text("查看历史修改") }, {
                        menu = false
                        detail("历史修改", state.previousDiffs.entries.reversed().joinToString("\n\n") { (id, text) ->
                            "轮次 ${id.takeLast(8)}\n$text"
                        })
                    })
                }
            }
        }
        if (state.historyLoading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp)) else HorizontalDivider()
        WorkspaceError(state.error, vm::dismissError, detail)
        if (!state.connected || state.historyCached) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    !state.connected -> "离线 · 草稿保存在本机"
                    state.historyLoading -> "上次内容 · 正在同步"
                    else -> "显示上次内容，尚未同步最新消息"
                }, Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant)
                if (!state.connected) TextButton(vm::connect, enabled = !state.busy) { Text("重新连接") }
                else if (!state.historyLoading) TextButton(vm::retryHistory) { Text("重新同步") }
            }
        }
        if (approvals.isNotEmpty()) InteractionBanner(approvalLabel(approvals), approvals.size) { approvalSheet = true }
        if (prompts.isNotEmpty()) CodexPromptPanel(prompts, vm::answerPrompt)
        else if (approvals.isEmpty() && (session.waitingForApproval || session.waitingForInput))
            Text("请在电脑端处理当前请求", Modifier.padding(horizontal = 16.dp), color = colors.primary, fontSize = 13.sp)
        state.editorError?.let { message ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), fontSize = 12.sp, color = colors.error)
                TextButton(vm::retryEditor, enabled = !state.editorLoading) { Text("重读草稿与回执") }
            }
        }
        if (state.connected && session.canAcceptDirectInput == false) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("此会话暂不接受直接输入，可保留草稿", Modifier.weight(1f), fontSize = 12.sp)
                TextButton(vm::retryHistory, enabled = !state.historyLoading) { Text("重新核对") }
            }
        }
        if (state.stopping && state.connected) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("正在核对停止结果", Modifier.weight(1f), fontSize = 12.sp)
            TextButton(vm::retryHistory, enabled = !state.historyLoading) { Text("刷新状态") }
        }
        val pending = state.uncertain?.string("clientId")
        val legacy = state.uncertain?.optBoolean("fromQueue") == true
        if (pending != null && !state.sending) {
            Surface(color = colors.tertiaryContainer) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (legacy) "旧版操作待核对，请检查原队列与历史" else "发送结果待核对，不会自动重发", Modifier.weight(1f), fontSize = 12.sp)
                    TextButton(vm::refresh, enabled = state.connected) { Text("刷新核对") }
                    TextButton({ confirmId = pending }) { Text("手动核对") }
                }
            }
            if (confirmId == pending) AlertDialog(onDismissRequest = { confirmId = null },
                title = { Text("解除待核对状态") }, text = { Text(if (legacy) "原消息可能仍在队列中。解除后保留本机副本，不会自动发送。" else "请先核对历史和队列。解除后保留草稿，不会自动发送。") },
                confirmButton = { TextButton({ vm.clearUncertain(pending); confirmId = null }) { Text("已核对，解除") } },
                dismissButton = { TextButton({ confirmId = null }) { Text("返回") } })
        }
        state.queueError?.let { error ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("队列待同步", Modifier.weight(1f), fontSize = 12.sp, color = colors.error)
                TextButton({ detail("队列读取失败", error) }) { Text("详情") }
                TextButton(vm::retryQueue, enabled = state.connected) { Text("重试") }
            }
        }
        val loadPhoto = remember(vm, session.id, state.profile.resumeIdentity, state.connected, vm.connectionRevision) {
            vm.photoLoader()
        }
        val paths = remember(state.profile.root, session.cwd) { ReplyImagePaths(state.profile.root, session.cwd) }
        val replyLoad = remember(paths, loadPhoto, state.lastSync) { vm.photoLoader(paths) }
        val rows = remember(state.items, state.outgoing, state.queue) {
            codexRows(state.items, state.outgoing, state.queue)
        }
        CompositionLocalProvider(LocalCodexContent provides vm) {
        ChatTimeline("Codex", state.items, rows.outgoing, emptyList(), state.historyCursor != null,
            state.historyLoading, state.historyError, state.connected, state.busy, Modifier.weight(1f),
            history = vm::moreHistory, retry = vm::retryHistory, detail = detail, diff = state.diff,
            dismissFailed = vm::dismissFailed, foldProcesses = true, loadPhoto = loadPhoto,
            replyPhotos = ReplyPhotos(paths, rememberPhotoViewer(replyLoad)))
        }
        ExecutionControls(state, vm)
        CodexQueue(rows.waiting, state, loadPhoto, vm)
        state.failedPhoto?.let { id ->
            val position = state.attachments.indexOfFirst { it.id == id }
            if (position >= 0 && !state.attachmentsBusy) TextButton({ vm.retryPhoto(id) },
                enabled = state.connected && !state.sending && state.uncertain == null) {
                Text("第 ${position + 1} 张上传失败 · 仅重试图片")
            }
        }
        state.uploadStatus?.let { Text(it, Modifier.padding(horizontal = 16.dp), fontSize = 12.sp, color = colors.primary) }
        CodexEditor(state, vm, session)
    }
    if (approvalSheet && approvals.isNotEmpty())
        CodexApprovalSheet(approvals, state.items, state.connected, vm::decide) { approvalSheet = false }
}

@Composable
private fun CodexEditor(state: UiState, vm: RemoteViewModel, session: SessionInfo) {
    val acceptsImages = state.imageCapability()
    if (acceptsImages == false || acceptsImages == null && state.attachments.isNotEmpty())
        Text(if (acceptsImages == false) "当前模型仅支持文字，换模型后可发送图片" else "当前模型的图片能力尚未确认",
            Modifier.padding(horizontal = 16.dp), fontSize = 12.sp)
    val pick = rememberAttachmentPicker(vm::attachmentScope, vm::addAttachment)
    ChatComposer(state.draft, vm::draft, state.sending,
        canSend = state.deliveryBlock() == null,
        send = { vm.send(steer = false, expected = session) },
        preferQueue = state.preferQueue, turnId = session.activeTurnId,
        steer = { vm.send(steer = true, expected = session) },
        turnReady = session.activeTurnId.isNotBlank() && !state.historyCached,
        attachments = state.attachments, attachmentsBusy = state.attachmentsBusy,
        canAttach = acceptsImages != false && !state.editorLoading && state.editorError == null && state.attachments.size < ImagePolicy.MESSAGE_MAX, attach = pick,
        removeAttachment = vm::removeAttachment, inFlight = session.runtime == "active",
        stop = if (state.connected && session.activeTurnId.isNotBlank()) ({ vm.interrupt(session) }) else null,
        stopping = state.stopping, connected = state.connected, loading = state.editorLoading,
        pending = state.uncertain != null)
}

@Composable
internal fun ConversationRow(row: WorkspaceSession, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = open, enabled = enabled, color = colors.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (row.pinned) Icon(Icons.Outlined.PushPin, "本机置顶", Modifier.size(16.dp), tint = colors.primary)
                if (row.unread) Text("未读", color = colors.primary, fontSize = 12.sp)
                Text(row.title, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (row.status.isNotEmpty()) {
                    val active = row.running || row.priority > 0
                    Surface(color = when {
                        row.status == "失败" -> colors.errorContainer
                        row.priority == 3 -> colors.tertiaryContainer
                        active -> colors.primaryContainer
                        else -> colors.surfaceVariant
                    }, shape = CircleShape) {
                        Text(row.status, Modifier.padding(horizontal = 9.dp, vertical = 3.dp), fontSize = 12.sp,
                            color = if (active) colors.onPrimaryContainer else colors.onSurface)
                    }
                }
            }
            if (row.preview.isNotBlank() && row.preview != row.title)
                Text(row.preview, fontSize = 13.sp, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.project.ifBlank { "未归类项目" }, Modifier.weight(1f),
                    fontSize = 12.sp, color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.updatedAt > 0) Text("更新于 ${messageTime(row.updatedAt)}",
                    fontSize = 11.sp, color = colors.onSurfaceVariant)
            }
        }
    }
}

internal fun processGroups(rows: List<ChatRow>, paths: ReplyImagePaths? = null): Map<String, List<ChatRow>> = buildMap {
    var first = 0
    while (first < rows.size) {
        if (chatRowRenderKind(rows[first], paths) != "processRow") { first++; continue }
        var end = first + 1
        while (end < rows.size && end - first < 20 && chatRowRenderKind(rows[end], paths) == "processRow") end++
        if (end > first + 1) put(rows[first].key, rows.subList(first, end))
        first = end
    }
}

@Composable
internal fun ProcessGroup(rows: List<ChatRow>, detail: (String, String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val failed = rows.count { processStatusFailed(it.item!!.status) }
    val colors = MaterialTheme.colorScheme
    OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        TextButton({ expanded = !expanded }, Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.Terminal, null, Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text("执行过程 · ${rows.size} 项", Modifier.weight(1f), fontSize = 13.sp)
            if (failed > 0) Text("$failed 项失败", fontSize = 12.sp, color = colors.error)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                if (expanded) "收起过程" else "查看过程")
        }
        if (expanded) Column(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp)) {
            rows.forEach { ProcessRow(it.item!!, detail) }
        }
    }
}
