package com.gmch.codexremote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Keep the tail visible: appending a message must change more than the counter. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun QueueDock(
    rows: List<ChatRow>, label: String, onExpand: () -> Unit, onChoose: (ChatRow) -> Unit,
    status: (ChatRow) -> String,
) {
    val colors = MaterialTheme.colorScheme
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val visible = when {
        keyboard && landscape -> 0
        keyboard -> 1
        else -> 2
    }
    val start = (rows.size - visible).coerceAtLeast(0)
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
        color = colors.surfaceContainerLow, shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = .22f))) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onExpand)
                .heightIn(min = 40.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Queue, null, Modifier.size(18.dp), tint = colors.primary)
                Text(label, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
                Text(if (rows.isEmpty()) "查看副本" else if (start > 0) "查看全部" else "长按消息可操作", fontSize = 12.sp, color = colors.onSurfaceVariant)
                Icon(Icons.Outlined.ExpandLess, "查看待发送消息", Modifier.size(18.dp))
            }
            for (i in start until rows.size) {
                val row = rows[i]
                key(row.key) {
                    val state = status(row)
                    val choose = { onChoose(row) }
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().combinedClickable(
                        onClickLabel = "查看待发消息", onClick = choose,
                        onLongClickLabel = "消息操作", onLongClick = choose
                    ).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(25.dp).background(colors.primaryContainer, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Text("${i + 1}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                color = colors.onPrimaryContainer)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 7.dp)) {
                            Text(if (row.inHistory) "聊天记录中已有此消息" else row.summary.ifBlank { "查看消息" }, fontSize = 15.sp, lineHeight = 21.sp,
                                maxLines = if (keyboard) 1 else 2, overflow = TextOverflow.Ellipsis)
                            Text(state, fontSize = 12.sp, lineHeight = 18.sp,
                                color = if (row.outgoing?.state in setOf(OutgoingState.FAILED, OutgoingState.UNCERTAIN)
                                    || row.queued?.hostState == "unknown") colors.error else colors.primary)
                        }
                        IconButton(choose) {
                            Icon(Icons.Outlined.MoreHoriz, "第 ${i + 1} 条待发消息的操作")
                        }
                    }
                }
            }
        }
    }
}
