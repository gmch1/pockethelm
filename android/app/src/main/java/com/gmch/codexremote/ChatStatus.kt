package com.gmch.codexremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared chat status and presentation helpers.
 * ViewModels own the state transitions; these functions decide what the UI
 * presents for a given state so the transitions stay unit-testable on the JVM.
 */

enum class TimelineView { Loading, Error, Empty, Content }

/** Empty state ("开始新会话") must only show after history truly loaded nothing. */
fun timelineView(itemCount: Int, loading: Boolean, error: String?): TimelineView = when {
    itemCount > 0 -> TimelineView.Content
    !error.isNullOrBlank() -> TimelineView.Error
    loading -> TimelineView.Loading
    else -> TimelineView.Empty
}

enum class AgentRun { Idle, Running, WaitingInteraction, Offline }

fun codexAgentRun(connected: Boolean, runtime: String, pendingApprovals: Int = 0): AgentRun = when {
    !connected -> AgentRun.Offline
    pendingApprovals > 0 -> AgentRun.WaitingInteraction
    runtime == "active" -> AgentRun.Running
    else -> AgentRun.Idle
}

fun agentRunLabel(run: AgentRun, idleLabel: String) = when (run) {
    AgentRun.Offline -> "离线 · 状态不更新"
    AgentRun.Running -> "执行中"
    AgentRun.WaitingInteraction -> "等待交互"
    AgentRun.Idle -> idleLabel
}

/**
 * User-facing text for a connection failure (task 2026-11-04-connection-error-leaks):
 * DNS resolution right after unlock usually means the network is not ready yet, so
 * the raw exception class name is replaced with an actionable message that keeps the
 * failing host. JSch wraps UnknownHostException into JSchException
 * ("Session.connect: java.net.UnknownHostException: host"), so the cause chain is
 * walked with a bounded depth before falling back to the original message.
 * [endpointLabel] names what failed to resolve (跳板机/开发机) so all DNS failures
 * are not mislabelled as the jump host.
 */
internal fun connectionFailureMessage(t: Throwable, endpointLabel: String = "连接"): String {
    var cause: Throwable? = t
    var depth = 0
    while (cause != null && depth < 8) {
        if (cause is java.net.UnknownHostException) {
            val host = cause.message?.trim().orEmpty()
            return if (host.isBlank() || host.length > 200)
                "无法解析${endpointLabel}地址：设备网络可能尚未就绪，请稍后点击重连"
            else "无法解析${endpointLabel}地址 $host：设备网络可能尚未就绪，请稍后点击重连"
        }
        cause = cause.cause
        depth += 1
    }
    return t.message ?: t.javaClass.simpleName
}

/** Short Chinese label for a timeline item status; unknown values hide instead of leaking English. */
fun timelineStatusLabel(status: String) = when (status) {
    "inProgress", "running" -> "执行中"
    "streaming" -> "生成中"
    "completed", "success" -> "已完成"
    "failed", "error" -> "失败"
    "declined" -> "已拒绝"
    "interrupted" -> "已中断"
    else -> ""
}

/** Statuses that keep a process row (or reasoning header) in its "working" presentation.
 *  Both camelCase and snake_case forms are accepted: engines are expected to normalize
 *  (AcpUpdates.mapStatus) but defensive matching keeps raw drift visible as "running". */
val processRunningStatuses = setOf("inprogress", "in_progress", "running", "streaming")

/** Statuses that render a process row in the failure color; everything else is settled. */
val processFailedStatuses = setOf("failed", "error", "declined", "denied")

fun processStatusRunning(status: String) = status.lowercase() in processRunningStatuses
fun processStatusFailed(status: String) = status.lowercase() in processFailedStatuses

/**
 * Codex-app-style single-line process rows (原型 codex-chat): the leading verb states the
 * outcome (已运行/已修改/已完成：), the rest is the item's own first meaningful line.
 * Tool calls keep the official "状态：标题" colon shape; shell commands read as "已运行 cmd".
 */
fun processRowLabel(item: TimelineItem): String {
    val running = processStatusRunning(item.status)
    val failed = processStatusFailed(item.status)
    val summary = processRowSummary(item.text, stripPrompt = item.kind == "commandExecution")
    if (item.status.isNotBlank() && !running && !failed && item.status !in setOf("completed", "success"))
        return (if (item.status in setOf("interrupted", "cancelled", "canceled")) "已中断" else "状态未知") + " · " + summary
    val prefix = when (item.kind) {
        "commandExecution" -> when {
            running -> "运行中 "; failed -> "失败："
            else -> "已运行 "
        }
        "fileChange" -> when {
            running -> "修改中 "; failed -> "失败："
            else -> "已修改 "
        }
        "webSearch" -> when {
            running -> "搜索中 "; failed -> "失败："
            else -> "已搜索 "
        }
        "mcpToolCall", "dynamicToolCall" -> when {
            running -> "处理中："; failed -> "失败："
            item.status.isBlank() -> ""
            else -> "${timelineStatusLabel(item.status).ifBlank { "已完成" }}："
        }
        else -> when {
            running -> "处理中："; failed -> "失败："
            item.status.isBlank() -> ""
            else -> "${timelineStatusLabel(item.status).ifBlank { "已完成" }}："
        }
    }
    return prefix + summary
}

/** First meaningful line, `$ ` prompt stripped for commands; blank text falls back to the kind. */
fun processRowSummary(text: String, stripPrompt: Boolean = false): String {
    val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val head = if (stripPrompt && line.startsWith("$ ")) line.removePrefix("$ ") else line
    return head.ifBlank { "执行中…" }
}

/** Reasoning summaries render as bold headers; only streaming ones stay gray. */
fun reasoningInProgress(item: TimelineItem) = processStatusRunning(item.status)

/**
 * Captured at dispatch: the connection generation, selection epoch, and session a
 * request was started for. A late result may only touch that exact scope — never a
 * session the user has since opened, nor state surviving a reconnect.
 */
data class RequestScope(val epoch: Int, val selection: Int = 0, val sessionId: String) {
    fun appliesTo(epoch: Int, selection: Int, sessionId: String?) =
        this.epoch == epoch && this.selection == selection && this.sessionId == sessionId
}

/**
 * A command persisted before dispatch shows as pending immediately, but while the
 * request is still in flight that is not an uncertain outcome — the protection
 * prompt only applies once the request has settled without a definite result.
 */
fun pendingProtectionVisible(pending: Boolean, inFlight: Boolean) = pending && !inFlight

/**
 * Shared guard for every async chat result (history load, send, cleanup in finally):
 * a late result may only touch the connection generation, selection epoch, and
 * session it was started for — never a session the user has since opened.
 */


@Composable
fun RunStatusDot(run: AgentRun, modifier: Modifier = Modifier) {
    when (run) {
        AgentRun.Running ->
            CircularProgressIndicator(modifier.size(10.dp), strokeWidth = 1.5.dp)
        else -> Box(modifier.size(8.dp).background(
            if (run == AgentRun.Offline) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), CircleShape))
    }
}

@Composable
fun RunStatusRow(run: AgentRun, label: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RunStatusDot(run)
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}
