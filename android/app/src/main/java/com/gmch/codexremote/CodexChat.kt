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
        state.uncertain != null && !state.sending -> "待确认"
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
                    DropdownMenuItem({ Text(if (session.id in state.pins) "取消置顶" else "置顶会话") },
                        { menu = false; vm.togglePin(session.id) })
                    if (session.runtime == "active" && session.activeTurnId.isNotBlank()) {
                        DropdownMenuItem({ Text("停止执行") }, { menu = false; vm.interrupt(session) },
                            enabled = state.connected && !state.stopping && !state.historyCached)
                    }
                    DropdownMenuItem({ Text(if (state.preferQueue) "改为默认立即发送" else "改为默认排队") },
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
                    DropdownMenuItem({ Text("工具与权限") }, { menu = false; tools = true })
                    DropdownMenuItem({ Text("查看文件改动") }, { menu = false; review = true })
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
                    !state.connected -> "已离线，草稿已保存在本地"
                    state.historyLoading -> "正在加载新消息…"
                    else -> "这是上次看到的内容，可能还有新消息。"
                }, Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant)
                if (!state.connected) TextButton(vm::connect, enabled = !state.busy) { Text("重新连接") }
                else if (!state.historyLoading) TextButton(vm::retryHistory) { Text("重新加载") }
            }
        }
        if (approvals.isNotEmpty()) InteractionBanner(approvalLabel(approvals), approvals.size) { approvalSheet = true }
        if (prompts.isNotEmpty()) CodexPromptPanel(prompts, vm::answerPrompt)
        else if (approvals.isEmpty() && (session.waitingForApproval || session.waitingForInput))
            Text("这条请求需要在电脑上处理", Modifier.padding(horizontal = 16.dp), color = colors.primary, fontSize = 13.sp)
        state.editorError?.let { message ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), fontSize = 12.sp, color = colors.error)
                TextButton(vm::retryEditor, enabled = !state.editorLoading) { Text("重新加载草稿") }
            }
        }
        if (state.connected && session.canAcceptDirectInput == false) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("当前暂不可发送，草稿已保留", Modifier.weight(1f), fontSize = 12.sp)
                TextButton(vm::retryHistory, enabled = !state.historyLoading) { Text("再试一次") }
            }
        }
        if (state.stopping && state.connected) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("正在确认是否已停止…", Modifier.weight(1f), fontSize = 12.sp)
            TextButton(vm::retryHistory, enabled = !state.historyLoading) { Text("刷新状态") }
        }
        val pending = state.uncertain?.string("clientId")
        val legacy = state.uncertain?.optBoolean("fromQueue") == true
        if (pending != null && !state.sending) {
            Surface(color = colors.tertiaryContainer) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (legacy) "请先检查记录和队列，确认上条是否已发出" else "上条消息状态未确认，请先别重发", Modifier.weight(1f), fontSize = 12.sp)
                    TextButton(vm::refresh, enabled = state.connected) { Text("刷新") }
                    TextButton({ confirmId = pending }) { Text("我已检查") }
                }
            }
            if (confirmId == pending) AlertDialog(onDismissRequest = { confirmId = null },
                title = { Text("确认已检查过聊天记录和队列？") }, text = { Text(if (legacy) "原消息可能仍在排队，本地已留副本，不会重发。" else "确认后可继续发消息，草稿会保留且不会自动发出。") },
                confirmButton = { TextButton({ vm.clearUncertain(pending); confirmId = null }) { Text("确认并继续") } },
                dismissButton = { TextButton({ confirmId = null }) { Text("返回") } })
        }
        state.queueError?.let { error ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("待发队列刷新失败", Modifier.weight(1f), fontSize = 12.sp, color = colors.error)
                TextButton({ detail("队列读取失败", error) }) { Text("详情") }
                TextButton(vm::retryQueue, enabled = state.connected) { Text("重试") }
            }
        }
        val loadPhoto = remember(vm, session.id, state.profile.resumeIdentity, state.connected, vm.connectionRevision) {
            vm.photoLoader()
        }
        val paths = remember(state.profile.root, session.cwd) { ReplyImagePaths(state.profile.root, session.cwd) }
        val replyLoad = remember(paths, loadPhoto) { vm.photoLoader(paths) }
        val rows = remember(state.items, state.outgoing, state.queue) {
            codexRows(state.items, state.outgoing, state.queue)
        }
        CompositionLocalProvider(LocalCodexContent provides vm) {
        ChatTimeline("Codex", state.items, rows.outgoing, emptyList(), state.historyCursor != null,
            state.historyLoading, state.historyError, state.connected, state.busy, Modifier.weight(1f),
            history = vm::moreHistory, retry = vm::retryHistory, detail = detail, diff = state.diff,
            dismissFailed = vm::dismissFailed, foldProcesses = true, loadPhoto = loadPhoto,
            replyPhotos = ReplyPhotos(paths, rememberPhotoViewer(replyLoad, vm.supportsPreviews)),
            olderLoading = state.olderLoading, olderFailed = state.olderFailed)
        }
        ExecutionControls(state, vm)
        CodexQueue(rows.waiting, state, loadPhoto, vm)
        state.failedPhoto?.let { id ->
            val position = state.attachments.indexOfFirst { it.id == id }
            if (position >= 0 && !state.attachmentsBusy) TextButton({ vm.retryPhoto(id) },
                enabled = state.connected && !state.sending && state.uncertain == null) {
                Text("第 ${position + 1} 张上传失败，点此重试")
            }
        }
        state.uploadStatus?.let { Text(it, Modifier.padding(horizontal = 16.dp), fontSize = 12.sp, color = colors.primary) }
        CodexEditor(state, vm, session)
    }
    if (approvalSheet && approvals.isNotEmpty())
        CodexApprovalSheet(approvals, state.items, state.connected, vm::decide, vm::readFullMessage) { approvalSheet = false }
}

@Composable
private fun CodexEditor(state: UiState, vm: RemoteViewModel, session: SessionInfo) {
    val acceptsImages = state.imageCapability()
    if (acceptsImages == false || acceptsImages == null && state.attachments.isNotEmpty())
        Text(if (acceptsImages == false) "当前模型不支持发图，切换模型后可用" else "正在确认该模型是否支持发图…",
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
                Text(row.title, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.updatedAt > 0) Text("更新于 ${messageTime(row.updatedAt)}",
                    fontSize = 11.sp, color = colors.onSurfaceVariant)
            }
            if (row.preview.isNotBlank() && row.preview != row.title)
                Text(row.preview, fontSize = 14.sp, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.Folder, null, Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                Text(row.project.ifBlank { "未选择项目" }, Modifier.weight(1f),
                    fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.status.isNotBlank() && row.status !in setOf("空闲", "未加载", "已完成")) {
                    val color = when {
                        row.status == "失败" -> colors.error
                        row.priority == 3 -> colors.tertiary
                        row.running -> colors.primary
                        else -> colors.onSurfaceVariant
                    }
                    if (row.priority == 3) Icon(Icons.Outlined.Info, null, Modifier.size(14.dp), tint = color)
                    else if (row.running) Icon(Icons.Outlined.PlayCircle, null, Modifier.size(14.dp), tint = color)
                    Text(row.status, color = color, fontSize = 12.sp)
                }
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
internal fun ProcessGroup(
    rows: List<ChatRow>,
    detail: (String, String) -> Unit,
    onInspect: ((TimelineItem, String) -> Unit)? = null
) {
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
            rows.forEach { ProcessRow(it.item!!, detail, onInspect) }
        }
    }
}
