package com.gmch.codexremote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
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
    queueHint: String = "补充内容将排队",
    steer: (() -> Unit)? = null, turnReady: Boolean = false, preferQueue: Boolean = false, turnId: String = "", draftOnly: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val running = inFlight
    val canChoose = running && steer != null
    val hasContent = draft.isNotBlank() || attachments.isNotEmpty()
    val editable = !attachmentsBusy && !sending
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 8.dp),
        shape = RoundedCornerShape(22.dp), color = colors.surface, border = BorderStroke(1.dp, colors.outline)) {
        Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
            if (attachments.isNotEmpty()) {
                val load = remember(attachments) {
                    val photos = attachments.associateBy { it.id }
                    val local: PhotoLoader = { _, _, id -> photos[id]?.data }
                    local
                }
                PhotoGallery(attachments.map { it.id }, "", rememberPhotoViewer(load), removeAttachment, editable)
            }
            BasicTextField(value = draft, onValueChange = change, maxLines = 5,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
                    .semantics { contentDescription = "消息输入框" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { inner ->
                    Box {
                        if (draft.isEmpty()) Text(when {
                            draftOnly -> "可以先写草稿…"
                            canChoose && !preferQueue -> "补充当前任务…"
                            running -> "补充下一条任务…"
                            else -> "输入任务…"
                        },
                            color = colors.onSurfaceVariant, fontSize = 15.sp)
                        inner()
                    }
                })
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (attach != null) IconButton(attach, enabled = editable && canAttach) {
                    if (attachmentsBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Outlined.Add, "添加图片")
                }
                if (attach == null) Spacer(Modifier.width(8.dp))
                Text(when {
                    loading -> "读取草稿中"
                    !connected -> "离线草稿"
                    draftOnly -> "草稿只保存在手机上"
                    sending -> "发送中"
                    pending -> "正在确认是否发出"
                    running && stopping -> "正在停止"
                    canChoose && !turnReady -> "正在查看任务进度…"
                    canChoose && !hasContent -> ""
                    canChoose && preferQueue -> "默认排队 · 长按可立即发送"
                    canChoose -> "长按发送可排队"
                    running -> queueHint
                    else -> ""
                }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant, fontSize = 12.sp)
                if (running && !hasContent) {
                    val canStop = connected && !stopping && stop != null
                    FilledIconButton(stop ?: {}, enabled = canStop,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.onSurface,
                            contentColor = colors.surface),
                        modifier = Modifier.semantics {
                            contentDescription = "停止执行"
                            if (!canStop) disabled()
                        }) { Icon(Icons.Outlined.Stop, null, Modifier.size(20.dp)) }
                } else if (canChoose) {
                    key(turnId, preferQueue, turnReady, stopping) {
                        FollowUpButton(send, checkNotNull(steer), preferQueue, canSend, turnReady && !stopping)
                    }
                } else FilledIconButton(send, enabled = canSend,
                    modifier = Modifier.semantics {
                        contentDescription = "发送消息"
                        if (!canSend) disabled()
                    }) {
                    Icon(Icons.Outlined.ArrowUpward, null)
                }
            }
        }
    }
}

/** A long press opens a choice. It never dispatches the draft on release. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun FollowUpButton(queue: () -> Unit, direct: () -> Unit, preferQueue: Boolean,
    canSend: Boolean, turnReady: Boolean) {
    var choosing by remember(canSend) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val primary = when {
        preferQueue -> "排队发送"
        turnReady -> "立即发送"
        else -> "选择排队发送"
    }
    val alternate = if (preferQueue) "立即发送" else "排队发送"
    val hasAlternative = !preferQueue || turnReady
    val enabled = canSend
    Box {
        Box(Modifier.size(48.dp).clip(CircleShape).combinedClickable(
            enabled = enabled, role = Role.Button, onClickLabel = primary,
            onLongClickLabel = if (hasAlternative) alternate else null,
            onLongClick = if (hasAlternative) ({ choosing = true }) else null,
            onClick = when {
                preferQueue -> queue
                turnReady -> direct
                else -> ({ choosing = true })
            }
        ).semantics {
            contentDescription = "发送消息"
            stateDescription = primary
            if (!enabled) disabled()
        }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp).background(if (enabled) colors.primary else colors.onSurface.copy(alpha = .12f),
                CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.ArrowUpward, null,
                    tint = if (enabled) colors.onPrimary else colors.onSurface.copy(alpha = .38f))
            }
        }
        DropdownMenu(choosing, { choosing = false }) {
            DropdownMenuItem({ Text(alternate) }, onClick = {
                choosing = false
                if (preferQueue) direct() else queue()
            }, enabled = enabled && hasAlternative, modifier = Modifier.semantics { contentDescription = alternate })
        }
    }
}
