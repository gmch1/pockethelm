package com.gmch.codexremote

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class SessionFilter(val label: String) {
    All("全部"), Running("运行中"), Waiting("待处理"), Unread("未读");

    fun matches(row: WorkspaceSession) = when (this) {
        All -> true
        Running -> row.running
        Waiting -> row.priority == 3
        Unread -> row.unread
    }
}

@Composable
internal fun SessionFilters(rows: List<WorkspaceSession>, selected: SessionFilter, select: (SessionFilter) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SessionFilter.entries.forEach { filter ->
            val count = if (filter == SessionFilter.Waiting || filter == SessionFilter.Unread)
                rows.count(filter::matches) else 0
            FilterChip(selected == filter, { select(filter) },
                label = { Text(filter.label + if (count > 0) " $count" else "", fontWeight = FontWeight.Medium) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.onSurface,
                    selectedLabelColor = MaterialTheme.colorScheme.surface,
                    containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)),
                border = null, shape = CircleShape)
        }
    }
}

/** A folder is the actual remote directory, including its parents, never just the basename. */
internal fun LazyListScope.sessionSections(
    rows: List<WorkspaceSession>, byProject: Boolean, folded: MutableList<String>,
    content: @Composable (WorkspaceSession) -> Unit
) {
    if (!byProject) {
        items(rows, key = { "thread:${it.id}" }) { content(it) }
        return
    }
    val groups = rows.groupBy { it.group }
    val duplicates = groups.values.groupingBy { it.first().project }.eachCount()
    for ((path, group) in groups) {
        val name = group.first().project
        val collapsed = path in folded
        item(key = "folder:$path") {
            Row(Modifier.fillMaxWidth().clickable {
                if (!folded.remove(path)) folded.add(path)
            }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(name.ifBlank { path.ifBlank { "未指定项目" } }, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if ((duplicates[name] ?: 0) > 1) Text(path, fontSize = 11.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(group.size.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(if (collapsed) Icons.Outlined.ChevronRight else Icons.Outlined.ExpandMore,
                    if (collapsed) "展开项目" else "折叠项目")
            }
        }
        if (!collapsed) items(group, key = { "thread:${it.id}" }) { row ->
            Box(Modifier.padding(start = 16.dp)) { content(row) }
        }
    }
}
