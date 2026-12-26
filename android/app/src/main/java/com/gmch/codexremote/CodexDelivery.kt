package com.gmch.codexremote

import com.gmch.codexremote.engines.contract.MessageDelivery

/** Keep a tap's delivery intent across resume, attachment upload and receipt persistence. */
internal fun validateCodexIntent(intent: MessageDelivery, session: SessionInfo, turn: String,
    stopping: Boolean = false, cached: Boolean = false) {
    check(!session.archived) { "请先恢复已归档会话" }
    check(!cached) { "请先同步当前会话，草稿已保留" }
    check(session.canAcceptDirectInput != false) { "暂时不能发送，草稿已保留。" }
    when (intent) {
        MessageDelivery.Start -> check(session.runtime != "active") { "当前已有任务执行，请选择排队或立即发送" }
        MessageDelivery.Steer -> check(!stopping && session.runtime == "active" && turn.isNotBlank() &&
            (session.activeTurnId.isBlank() || session.activeTurnId == turn)) {
            "刚才的任务已结束或正在停止。消息没发出，草稿已保留。"
        }
        // The server drains the queue itself if the previous turn just ended.
        MessageDelivery.Queue, MessageDelivery.Auto -> Unit
    }
}

/** Only native history and non-queue submissions belong in the transcript. */
internal data class CodexRows(val outgoing: List<OutgoingMessage>, val waiting: List<ChatRow>)

internal fun codexRows(items: List<TimelineItem>, outgoing: List<OutgoingMessage>, queue: List<QueuedMessage>): CodexRows {
    val confirmed = items.asSequence().filter { it.kind == "userMessage" }
        .map { it.clientId }.filter { it.isNotBlank() }.toSet()
    // A matching transcript row does not release the host's durable stop.
    val waiting = queue.filterNot { it.clientId in confirmed && it.hostState != "unknown" }.distinctBy { it.clientId.ifBlank { it.id } }
    val queuedIds = waiting.map { it.clientId }.filter { it.isNotBlank() }.toSet()
    val (local, body) = outgoing.filterNot { it.clientId in queuedIds || it.clientId in confirmed }
        .partition { it.confirmedItem == null && (it.queueIntent || it.state == OutgoingState.QUEUED) }
    // Keep the row mounted when a local submission becomes a host or native queue entry.
    return CodexRows(body, waiting.map { ChatRow("queue-${it.clientId.ifBlank { it.id }}", queued = it, inHistory = it.clientId in confirmed) } +
        local.map { ChatRow("queue-${it.clientId}", outgoing = it) })
}

/** One gate for editor affordances and the initial write, independent from the stop latch. */
internal fun UiState.deliveryBlock(): String? = when {
    selected == null || !connected -> "会话尚未连接"
    selected.archived -> "请先恢复已归档会话"
    historyCached || editorLoading || editorError != null -> "历史、草稿或回执待确认"
    selected.canAcceptDirectInput == false -> "此会话暂不接受直接输入"
    replacing -> "正在停止当前任务并等待发送"
    busy || sending || attachmentsBusy -> "当前操作尚未完成"
    uncertain != null || outgoing.any { it.state == OutgoingState.SENDING } -> "上一条消息待确认"
    draft.isBlank() && attachments.isEmpty() -> "请先输入消息或添加图片"
    attachments.isNotEmpty() && imageCapability() == false -> "当前模型仅支持文字"
    else -> null
}

/** A queue removal can precede the userMessage event. Keep a read-only indication,
 * never an actionable queue entry and never a claim that the engine ran the message. */
internal fun UiState.withQueueSnapshot(next: List<QueuedMessage>): UiState {
    val visible = next.mapTo(hashSetOf()) { it.clientId }
    items.filter { it.kind == "userMessage" }.mapTo(visible) { it.clientId }
    val left = (queue + handoffs).filter { it.clientId.isNotBlank() && it.clientId !in visible }
        .distinctBy { it.clientId }.take(20)
    return copy(queue = next, queueError = null, handoffs = left)
}

internal val UiState.queueHandoff get() = handoffs.firstOrNull()

internal fun List<QueuedMessage>.blocker() = firstOrNull { it.hostState == "unknown" }
    ?: firstOrNull { it.hostState == "paused" }

/** Never stop first if older work would be paused ahead of the new message. */
internal fun UiState.canReplaceTurn(): Boolean =
    foreground && deliveryBlock() == null && !stopping && queueError == null && queue.isEmpty() &&
        selected?.runtime == "active" && selected.activeTurnId.isNotBlank() &&
        outgoing.none { it.state == OutgoingState.QUEUED || it.state == OutgoingState.UNCERTAIN }
