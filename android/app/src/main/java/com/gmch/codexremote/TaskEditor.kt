package com.gmch.codexremote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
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
    steer: (() -> Unit)? = null, turnReady: Boolean = false, preferQueue: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val running = inFlight
    val canChoose = running && steer != null
    val hasContent = draft.isNotBlank() || attachments.isNotEmpty()
    val showChoices = canChoose && hasContent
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
                            canChoose -> "补充当前任务…"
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
                    sending -> "发送中"
                    pending -> "等待核对"
                    showChoices -> ""
                    canChoose && stopping -> "正在停止"
                    canChoose && !turnReady -> "正在同步当前回合"
                    canChoose -> "可立即发送或排队"
                    running -> queueHint
                    else -> "新消息"
                }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant, fontSize = 12.sp)
                if (running) {
                    val canStop = connected && !stopping && stop != null
                    TextButton(stop ?: {},
                        enabled = canStop,
                        modifier = Modifier.semantics {
                            contentDescription = "停止执行"
                            if (!canStop) disabled()
                        },
                        colors = ButtonDefaults.textButtonColors(containerColor = colors.errorContainer, contentColor = colors.error),
                        contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Icon(Icons.Outlined.Stop, null, Modifier.size(18.dp))
                        Text(if (stopping) "停止中" else "停止", fontSize = 13.sp)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                if (showChoices) {
                    val direct = checkNotNull(steer)
                    val canSteer = canSend && turnReady && !stopping
                    val steerLabel = when { stopping -> "停止中"; !turnReady -> "同步中"; else -> "立即发送" }
                    OutlinedButton(if (preferQueue) direct else send, enabled = if (preferQueue) canSteer else canSend,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.semantics { contentDescription = if (preferQueue) "立即发送" else "排队发送" }) {
                        Text(if (preferQueue) steerLabel else "排队", fontSize = 13.sp, maxLines = 1)
                    }
                    Spacer(Modifier.width(6.dp))
                    Button(if (preferQueue) send else direct, enabled = if (preferQueue) canSend else canSteer,
                        modifier = Modifier.semantics { contentDescription = if (preferQueue) "排队发送" else "立即发送" },
                        contentPadding = PaddingValues(horizontal = 10.dp)) {
                        Icon(Icons.Outlined.ArrowUpward, null, Modifier.size(18.dp))
                        Text(if (preferQueue) "排队" else steerLabel, fontSize = 13.sp, maxLines = 1)
                    }
                } else if (!running || hasContent) FilledIconButton(send, enabled = canSend,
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
