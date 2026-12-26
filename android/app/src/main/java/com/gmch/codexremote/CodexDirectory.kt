package com.gmch.codexremote

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

internal fun SessionInfo.withReadState(read: JSONObject?): SessionInfo =
    if (read == null || read.string("revision").isBlank()) this else
        copy(readRevision = read.string("revision"), unread = !read.isNull("firstUnread"))

internal fun UiState.applyDirectoryEvent(method: String, p: JSONObject): UiState {
    val started = p.optJSONObject("thread")?.takeIf { it.string("id").isNotBlank() }?.let(SessionInfo::parse)
    val id = started?.id ?: p.string("threadId").ifBlank { return this }
    fun update(row: SessionInfo): SessionInfo {
        if (row.id != id) return row
        return when (method) {
            "thread/name/updated" -> row.copy(title = p.string("threadName").ifBlank { row.preview.ifBlank { "新会话" } })
            "thread/readState/changed" -> row.withReadState(p.optJSONObject("readState"))
            "thread/archived" -> row.copy(archived = true)
            "thread/unarchived" -> row.copy(archived = false)
            "thread/closed" -> row.copy(runtime = "notLoaded", activeTurnId = "", activeFlags = emptySet(),
                canAcceptDirectInput = null)
            "thread/started" -> if (started != null) started.copy(readRevision = row.readRevision, unread = row.unread,
                activeTurnId = started.activeTurnId.ifEmpty { if (started.runtime == "active") row.activeTurnId else "" }) else row
            else -> row
        }
    }
    val next = selected?.let(::update)
    val closed = method == "thread/closed" && selected?.id == id
    val restored = if (method == "thread/unarchived") archives.firstOrNull { it.id == id }?.copy(archived = false) else null
    val directory = when (method) {
        "thread/archived" -> sessions.filterNot { it.id == id }
        "thread/started", "thread/unarchived" ->
            (sessions.map(::update) + listOfNotNull(started ?: restored)).distinctBy { it.id }
        else -> sessions.map(::update)
    }
    return copy(selected = next, sessions = directory, stopping = if (closed) false else stopping,
        queue = if (closed) emptyList() else queue,
        archives = if (method == "thread/unarchived") archives.filterNot { it.id == id } else archives.map(::update),
        prompts = if (closed) prompts.filterNot { it.threadId == id } else prompts,
        approvals = if (closed) approvals.filterNot { it.threadId == id } else approvals)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArchiveSheet(state: UiState, vm: RemoteViewModel, close: () -> Unit) {
    LaunchedEffect(vm, state.connected) { if (state.connected) vm.loadArchives(false) }
    ModalBottomSheet(onDismissRequest = close) {
        Text("已归档会话", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp))
        state.archiveError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(16.dp)) {
            items(state.archives, key = { it.id }) { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, maxLines = 2)
                        Text(item.cwd, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton({ vm.unarchive(item.id) }, enabled = state.connected && !state.busy) { Text("恢复") }
                }
                HorizontalDivider()
            }
            item {
                if (state.archives.isEmpty() && !state.busy && state.archiveError == null) Text("暂无归档")
                if (state.archiveCursor != null || state.archiveError != null)
                    TextButton({ vm.loadArchives(state.archiveCursor != null) }, enabled = state.connected && !state.busy) { Text("继续读取") }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

/** A bounded foreground-only recovery budget. Manual disconnect never schedules work. */
internal fun reconnectDelay(attempt: Int, foreground: Boolean, manual: Boolean): Long? =
    if (!foreground || manual) null else listOf(1500L, 4000L, 10_000L).getOrNull(attempt)

internal fun UiState.pendingThreadIds(): Set<String> = pendingSessions + blockedQueues +
    approvals.filterNot { it.sent }.map { it.threadId } + prompts.filterNot { it.sent }.map { it.threadId } +
    sessions.filter { it.waitingForInput || it.waitingForApproval }.map { it.id }
