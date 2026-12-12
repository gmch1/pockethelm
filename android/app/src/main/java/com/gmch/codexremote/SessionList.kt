package com.gmch.codexremote

/**
 * Cross-project flat list, newest first (原型 codex-list-v2): one row per session with
 * project / status / time on the second line. Filters compose: project path, running-only,
 * then free-text search over title, project and path.
 */
internal data class WorkspaceProject(val key: String, val path: String, val name: String, val count: Int)

internal fun selectSessions(sessions: List<WorkspaceSession>, query: String, projectPath: String,
    onlyRunning: Boolean, newestFirst: Boolean, prioritize: Boolean = false): List<WorkspaceSession> {
    val text = query.trim()
    return sessions.asSequence()
        .filter { projectPath.isEmpty() || it.group == projectPath }
        .filter { !onlyRunning || it.running }
        .filter { text.isEmpty() || it.title.contains(text, true) || it.project.contains(text, true) || it.path.contains(text, true) }
        .sortedWith(compareByDescending<WorkspaceSession> { it.pinned }.thenByDescending { if (prioritize) it.priority else 0 }
            .then(if (newestFirst) compareByDescending { it.updatedAt } else compareBy { it.updatedAt }))
        .toList()
}

internal fun relativeActivityTime(millis: Long, now: Long = System.currentTimeMillis()): String {
    if (millis <= 0) return ""
    val minutes = ((now - millis).coerceAtLeast(0) / 60_000)
    return when {
        minutes < 1 -> "刚刚"
        minutes < 60 -> "${minutes} 分钟"
        minutes < 1440 -> "${minutes / 60} 小时"
        minutes < 2880 -> "昨天"
        else -> "${minutes / 1440} 天"
    }
}

/** Never fall back to an unrelated alphabetically first project. */
internal fun creationDirectory(selection: String, root: String) = selection.takeIf { it.startsWith('/') } ?: root

internal data class DirectoryWindow(val sessions: List<SessionInfo>, val cursor: String?, val pages: Int)

/** Refresh the loaded depth. Allow one extra page if new rows pushed the old boundary down. */
internal suspend fun readDirectoryWindow(previous: DirectoryWindow, append: Boolean,
    read: suspend (String?) -> Pair<List<SessionInfo>, String?>): DirectoryWindow {
    if (append && previous.cursor == null) return previous
    val entries = linkedMapOf<String, SessionInfo>()
    if (append) previous.sessions.forEach { entries[it.id] = it }
    val boundary = previous.sessions.lastOrNull()?.id.takeIf { !append && previous.pages > 1 }
    var cursor = if (append) previous.cursor else null
    var pages = if (append) previous.pages else 0
    val seen = mutableSetOf<String>()
    cursor?.let(seen::add)
    do {
        val (rows, next) = read(cursor)
        rows.forEach { entries.putIfAbsent(it.id, it) }
        pages++
        cursor = next?.takeIf { it.isNotBlank() }
        check(cursor == null || seen.add(cursor)) { "会话分页游标重复" }
    } while (cursor != null && !append && (pages < previous.pages ||
        (pages == previous.pages && boundary != null && boundary !in entries)))
    return DirectoryWindow(entries.values.toList(), cursor, pages)
}

internal data class SearchCursor(val titles: String?, val content: String?)
internal data class SearchPage(val matches: List<SessionInfo>, val next: SearchCursor?, val titleOnly: Boolean)
internal class CodexSearch(
    val read: suspend (String, SearchCursor?) -> SearchPage,
    val open: (SessionInfo) -> Unit
)
