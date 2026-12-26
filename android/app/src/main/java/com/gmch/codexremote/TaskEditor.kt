package com.gmch.codexremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Sending a follow-up and stopping the running task are independent decisions. */
@Composable
internal fun ChatComposer(
    draft: String, change: (String) -> Unit, sending: Boolean, canSend: Boolean, send: () -> Unit,
    attachments: List<ChatAttachment> = emptyList(), attachmentsBusy: Boolean = false,
    canAttach: Boolean = false, attach: (() -> Unit)? = null, removeAttachment: (String) -> Unit = {},
    inFlight: Boolean = false, stop: (() -> Unit)? = null, stopping: Boolean = false,
    connected: Boolean = true, loading: Boolean = false, pending: Boolean = false,
    steer: (() -> Unit)? = null, turnReady: Boolean = false, preferQueue: Boolean = true, turnId: String = "", draftOnly: Boolean = false,
    controls: (@Composable () -> Unit)? = null, stopAndSend: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val running = inFlight
    val canChoose = running && steer != null
    val hasContent = draft.isNotBlank() || attachments.isNotEmpty()
    val editable = !attachmentsBusy && !sending
    val quote = LocalDraftQuote.current
    val prefix = quote?.prefix?.takeIf { draft.startsWith(it) }.orEmpty()
    val editor = draft.removePrefix(prefix)
    val focus = remember { FocusRequester() }
    LaunchedEffect(prefix) { if (prefix.isNotEmpty()) focus.requestFocus() }
    var fullscreen by remember { mutableStateOf(false) }
    if (fullscreen) androidx.compose.ui.window.Dialog(
        onDismissRequest = { fullscreen = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("编辑草稿", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ fullscreen = false }) { Text("完成") }
                }
                OutlinedTextField(draft, change, Modifier.fillMaxWidth().weight(1f),
                    placeholder = { Text("输入任务…") })
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 8.dp)
        .floatPanel(26).padding(5.dp)) {
        if (prefix.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(6.dp).clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceVariant), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FormatQuote, null, Modifier.padding(8.dp), tint = colors.primary)
                Text(prefix.removePrefix("> ").trim(), Modifier.weight(1f).clickable { fullscreen = true },
                    maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                IconButton({ quote?.detach(); change(editor) }) { Icon(Icons.Outlined.Close, "移除引用") }
            }
        }
        if (attachments.isNotEmpty()) {
            val load = remember(attachments) {
                val photos = attachments.associateBy { it.id }
                val local: PhotoLoader = { _, _, id, _ -> photos[id]?.data }
                local
            }
            PhotoGallery(attachments.map { it.id }, "", rememberPhotoViewer(load), removeAttachment, editable)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (attach != null) IconButton(attach, enabled = editable && canAttach) {
                if (attachmentsBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Add, "添加图片")
            }
            controls?.invoke()
            BasicTextField(value = editor, onValueChange = { change(prefix + it) }, maxLines = if (androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) 2 else 5,
                modifier = Modifier.weight(1f).focusRequester(focus).padding(horizontal = 8.dp, vertical = 4.dp)
                    .semantics { contentDescription = "消息输入框" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { inner ->
                    Box {
                        if (editor.isEmpty()) Text(when {
                            prefix.isNotEmpty() -> "回复引用…"
                            loading -> "正在读取草稿…"
                            draftOnly || !connected -> "离线草稿…"
                            pending -> "等待确认…"
                            sending -> "正在发送…"
                            stopping -> "正在停止…"
                            canChoose && !preferQueue && turnReady && !stopping -> "补充当前任务…"
                            running -> "本轮结束后发送…"
                            else -> "给 Codex 发消息…"
                        },
                            color = colors.onSurfaceVariant, fontSize = 15.sp)
                        inner()
                    }
                })
            if (hasContent) {
                IconButton({ fullscreen = true }, Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.OpenInFull, "全屏编辑", Modifier.size(17.dp))
                }
            }
            if (canChoose && hasContent) {
                key(turnId, turnReady, stopping, preferQueue, draft, attachments.map { it.id }) {
                    FollowUpActions(send, checkNotNull(steer), stopAndSend, preferQueue,
                        canSend && !stopping, turnReady && !stopping)
                }
            }
            if (running && !hasContent) {
                val canStop = connected && !stopping && stop != null
                FilledIconButton(stop ?: {}, enabled = canStop,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.onSurface,
                        contentColor = colors.surface),
                    modifier = Modifier.semantics {
                        contentDescription = "停止执行"
                        if (!canStop) disabled()
                    }) { Icon(Icons.Outlined.Stop, null, Modifier.size(20.dp)) }
            }
            if (!running || !canChoose && hasContent) FilledIconButton(send, enabled = canSend,
                modifier = Modifier.semantics {
                    contentDescription = "发送消息"
                    if (!canSend) disabled()
                }) {
                Icon(Icons.Outlined.ArrowUpward, null)
            }
        }
    }
}

/** Both buttons act on this draft only. Long press exposes the less common stop-and-send. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun FollowUpActions(
    queue: () -> Unit, steer: () -> Unit, stopAndSend: (() -> Unit)?,
    preferQueue: Boolean, enabled: Boolean, turnReady: Boolean,
) {
    val primaryQueue = preferQueue || !turnReady
    var options by remember(enabled) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    if (turnReady) {
        TextButton(if (primaryQueue) steer else queue, enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(if (primaryQueue) "插话" else "排队", maxLines = 1)
        }
    }
    val label = if (primaryQueue) "排队" else "插话"
    val primary = if (primaryQueue) queue else steer
    val shape = RoundedCornerShape(24.dp)
    Row(Modifier.heightIn(min = 40.dp).clip(shape)
        .background(if (enabled) colors.primary else colors.surfaceVariant)
        .combinedClickable(
            enabled = enabled, role = Role.Button, onClickLabel = label,
            onClick = primary, onLongClickLabel = "更多发送方式", onLongClick = { options = true },
        ).semantics {
            contentDescription = "发送消息"
            stateDescription = if (primaryQueue) "排队，本轮结束后发送" else "插话，下一步生效"
        }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant
        Text(label, color = tint, maxLines = 1)
        Icon(Icons.Outlined.ArrowUpward, null, Modifier.size(18.dp), tint = tint)
    }
    if (options) ModalBottomSheet(onDismissRequest = { options = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("发送方式", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(12.dp))
            DropdownMenuItem({ Column { Text("插话"); Text("不打断，下一步生效", fontSize = 12.sp) } }, { options = false; steer() },
                enabled = turnReady, leadingIcon = { Icon(Icons.Outlined.SubdirectoryArrowRight, null) },
                modifier = Modifier.semantics { contentDescription = "立即发送" })
            DropdownMenuItem({ Column { Text("排队"); Text("本轮结束后发送", fontSize = 12.sp) } }, { options = false; queue() },
                leadingIcon = { Icon(Icons.Outlined.Schedule, null) })
            HorizontalDivider()
            DropdownMenuItem({ Column { Text("中断并发送"); Text(if (stopAndSend != null) "停止当前任务，先处理这条" else "需确认回合且队列为空", fontSize = 12.sp) } },
                { options = false; stopAndSend?.invoke() }, enabled = turnReady && stopAndSend != null,
                leadingIcon = { Icon(Icons.Outlined.StopCircle, null) })
        }
    }
}
