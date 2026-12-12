package com.gmch.codexremote

/**
 * Cross-project flat list, newest first (原型 codex-list-v2): one row per session with
 * project / status / time on the second line. Filters compose: project path, running-only,
 * then free-text search over title, project and path.
 */
internal data class WorkspaceProject(val key: String, val path: String, val name: String, val count: Int)

internal fun selectSessions(sessions: List<WorkspaceSession>, query: String, projectPath: String,
    onlyRunning: Boolean, newestFirst: Boolean): List<WorkspaceSession> {
    val text = query.trim()
    return sessions.asSequence()
        .filter { projectPath.isEmpty() || it.group == projectPath }
        .filter { !onlyRunning || it.running }
        .filter { text.isEmpty() || it.title.contains(text, true) || it.project.contains(text, true) || it.path.contains(text, true) }
        .toList()
        .let { if (newestFirst) it.sortedWith(compareByDescending<WorkspaceSession> { row -> row.priority }
            .thenByDescending { row -> row.updatedAt }) else it.sortedBy { row -> row.updatedAt } }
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
