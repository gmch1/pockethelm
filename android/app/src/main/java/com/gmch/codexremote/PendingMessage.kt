package com.gmch.codexremote

import com.gmch.codexremote.engines.contract.MessagePhotos

/**
 * A locally-sent message that has been shown in the chat immediately, before (or without)
 * the server confirming it into history. These are display/reconciliation records only —
 * never faked server history. The UI merges them into the timeline; the ViewModel owns
 * the per-session state transitions and drops each entry once the real message (or its
 * queue entry) shows up under the same client id.
 */
enum class OutgoingState { SENDING, ACCEPTED, QUEUED, FAILED, UNCERTAIN }

/** Map key isolating local records by dev-environment identity and session. */
data class OutgoingKey(val env: String, val sessionId: String)

data class OutgoingMessage(
    val sessionId: String,
    val clientId: String,
    val text: String,
    val state: OutgoingState,
    /** Receipt from the server ack, e.g. 已接收 / 已排队 / 已插入; may be refined per engine. */
    val receipt: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    /** Server rows visible at submission; null denotes a restored record without an anchor. */
    val precedingItemIds: List<String>? = null,
    /** Exact server userMessage found outside the loaded history window; presentation only. */
    val confirmedItem: TimelineItem? = null,
    val photos: MessagePhotos? = null,
    val queueIntent: Boolean = false
)

/**
 * Label shown on the local bubble. ACK receipts state what the server did with the
 * submission, never that the model has read it. A failed dispatch (explicit server
 * rejection) shows 发送失败; only a lost connection/response is 结果待确认.
 */
fun outgoingStatusLabel(m: OutgoingMessage): String = when (m.state) {
    OutgoingState.SENDING -> "发送中"
    OutgoingState.UNCERTAIN -> "结果待确认"
    OutgoingState.FAILED -> "发送失败"
    OutgoingState.QUEUED -> m.receipt.ifBlank { "已排队" }
    OutgoingState.ACCEPTED -> m.receipt.ifBlank { "已接收" }
}

/**
 * Drop local records that have been reconciled into real history/queue entries by client id.
 * Text is never compared: identical text may be sent multiple times on purpose. Client ids
 * from non-user items do not count as reconciliation — only a real userMessage (or the
 * matching queue entry) proves the sent message landed.
 */
fun reconcileOutgoingList(
    outgoing: List<OutgoingMessage>, itemClientIds: Set<String>, queueClientIds: Set<String>
): List<OutgoingMessage> = outgoing.filter { it.clientId !in itemClientIds && it.clientId !in queueClientIds }

/** One renderable row of the chat timeline: server item, local outgoing bubble, or queue entry. */
data class ChatRow(
    val key: String, val item: TimelineItem? = null,
    val outgoing: OutgoingMessage? = null, val queued: QueuedMessage? = null,
    val anchorIds: List<String>? = null,
    val inHistory: Boolean = false
) {
    val id: String get() = item?.id ?: outgoing?.clientId ?: queued?.id.orEmpty()
    val text: String get() = outgoing?.text ?: queued?.text ?: item?.text.orEmpty()
    val photos get() = outgoing?.photos ?: queued?.photos ?: item?.photos
    val summary: String get() = photos?.let {
        listOf("${it.ids.size} 张图片", it.caption).filter(String::isNotBlank).joinToString(" · ")
    } ?: text
    val clientId get() = outgoing?.clientId ?: queued?.clientId ?: item?.clientId.orEmpty()
    val timestampMs: Long get() = outgoing?.createdAt ?: item?.timestampMs ?: 0
    val isUserRow: Boolean get() = item?.kind == "userMessage" || outgoing != null || queued != null
}

/**
 * Presentation pass over the timeline rows: blank reasoning summaries drop (they carry no
 * content), everything else stays inline — the Codex-app layout shows every process item
 * as its own row instead of a collapsed group. Keys are the original item keys, so an
 * item updating in place never re-mounts its row.
 */
fun readingRows(rows: List<ChatRow>): List<ChatRow> =
    rows.filterNot { row -> row.item?.let { it.kind == "reasoning" && it.text.isBlank() } == true }

/**
 * Which renderer a timeline row uses (R28): server history userMessage must share the
 * local bubble — the old TimelineCard had this branch and the restyle lost it. Pure so
 * JVM tests lock the branch order; [com.gmch.codexremote.ChatTimeline] dispatches on it.
 */
internal fun chatRowRenderKind(row: ChatRow, paths: ReplyImagePaths? = null): String = when {
    row.outgoing != null -> "userBubble"
    row.queued != null -> "userBubble"
    row.item?.kind == "userMessage" -> "userBubble"
    // imageView is a tool observation. A private workspace or temporary input is not a failed reply.
    row.item?.kind == "imageView" -> if (paths?.nativeImage(row.item.entityId) != null) "image" else "processRow"
    row.item?.kind == "imageGeneration" -> "image"
    row.item?.kind == "reasoning" -> "reasoningHeader"
    row.item?.kind in setOf("agentMessage", "plan") -> "agentParagraph"
    row.item != null -> "processRow"
    else -> "hidden"
}

/**
 * Merge server items with not-yet-reconciled local outgoing records and queue entries.
 * Loaded server items keep their order. Anchored local submissions keep their original
 * position; verified off-window items use the server identity without receipt styling.
 * Queue rows are deduped against history: when a real userMessage has arrived but the
 * queue snapshot is stale, the message must not show up twice.
 */
fun buildChatRows(
    items: List<TimelineItem>, outgoing: List<OutgoingMessage>, queue: List<QueuedMessage> = emptyList()
): List<ChatRow> {
    val itemClientIds = items.filter { it.kind == "userMessage" }.map { it.clientId }.filter { it.isNotBlank() }.toSet()
    val queueClientIds = queue.map { it.clientId }.filter { it.isNotBlank() }.toSet()
    val rows = items.map { ChatRow(key = it.id, item = it) }
    val serverIds = items.filter { it.kind == "userMessage" }.map { it.id }.toSet()
    val pending = outgoing.filter { it.clientId !in itemClientIds && it.clientId !in queueClientIds && it.confirmedItem?.id !in serverIds }
        .map { message ->
            val confirmed = message.confirmedItem
            if (confirmed != null) ChatRow(key = confirmed.id, item = confirmed,
                anchorIds = message.precedingItemIds)
            else ChatRow(key = "outgoing-${message.clientId}", outgoing = message, anchorIds = message.precedingItemIds)
        }
    val queueRows = queue.filter { it.clientId !in itemClientIds }
        .map { ChatRow(key = "queue-${it.id.ifBlank { it.clientId }}", queued = it) }
    val anchored = pending.filter { it.anchorIds != null && it.outgoing?.state != OutgoingState.QUEUED }
    val positions = items.mapIndexed { index, item -> item.id to index }.toMap()
    val groups = anchored.groupBy { row ->
        row.anchorIds!!.asReversed().firstNotNullOfOrNull { positions[it] } ?: -1
    }
    // Keep submissions at their original boundary, never behind future replies. If
    // the anchor left the loaded window, show before that window rather than at its tail.
    return buildList {
        addAll(groups[-1].orEmpty())
        rows.forEachIndexed { index, row -> add(row); addAll(groups[index].orEmpty()) }
        addAll(pending.filterNot { it in anchored })
        addAll(queueRows)
    }
}

fun textArray(text: String): org.json.JSONArray = org.json.JSONArray().put(obj("type" to "text", "text" to text))
