package com.gmch.codexremote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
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
    insert: (ChatRow) -> (() -> Unit)?, status: (ChatRow) -> String,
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
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.End) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onExpand)
            .heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Schedule, null, Modifier.size(16.dp), tint = colors.primary)
            Text(label, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
            Text(if (rows.isEmpty()) "查看副本" else "查看全部", fontSize = 12.sp, color = colors.onSurfaceVariant)
            Icon(Icons.Outlined.ExpandLess, "查看待发送消息", Modifier.size(18.dp))
        }
        for (i in start until rows.size) {
            val row = rows[i]
            key(row.key) {
                val choose = { onChoose(row) }
                val promote = insert(row)
                val warning = row.outgoing?.state in setOf(OutgoingState.FAILED, OutgoingState.UNCERTAIN) ||
                    row.queued?.hostState in setOf("unknown", "paused")
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End) {
                    Column(Modifier.weight(1f, fill = false).combinedClickable(
                        onClickLabel = "查看待发消息", onClick = choose,
                        onLongClickLabel = "消息操作", onLongClick = choose),
                        horizontalAlignment = Alignment.End) {
                        Surface(shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
                            color = if (warning) colors.errorContainer else colors.primaryContainer.copy(alpha = .65f)) {
                            Text(if (row.inHistory) "聊天记录中已有此消息" else row.summary.ifBlank { "查看消息" },
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp), fontSize = 14.sp,
                                maxLines = if (keyboard) 1 else 2, overflow = TextOverflow.Ellipsis)
                        }
                        Text(status(row), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (warning) colors.error else colors.onSurfaceVariant)
                    }
                    if (promote != null) {
                        TextButton(promote, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("插入", fontSize = 13.sp)
                        }
                    } else IconButton(choose) {
                        Icon(Icons.Outlined.MoreHoriz, "第 ${i + 1} 条待发消息的操作")
                    }
                }
            }
        }
    }
}
