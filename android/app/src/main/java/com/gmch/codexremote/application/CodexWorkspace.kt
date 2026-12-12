package com.gmch.codexremote.application

import com.gmch.codexremote.*
import com.gmch.codexremote.engines.contract.MessagePhotos
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main-dispatcher session state, independent of the visible page. A workspace is replaced on
 * environment change. History/pagination and live events share this ordered item map.
 */
internal class CodexWorkspace {
    private val threads = LinkedHashMap<String, CodexConversation>(16, 0.75f, true)
    fun thread(id: String): CodexConversation = threads.getOrPut(id) { CodexConversation() }
    fun known(id: String) = threads[id]
    fun trim(selected: String?, protected: Set<String>) {
        val iter = threads.iterator()
        while (threads.size > 12 && iter.hasNext()) {
            val (id, value) = iter.next()
            if (id != selected && id !in protected && !value.running) iter.remove()
        }
    }
    fun disconnect() = threads.values.forEach { it.disconnected() }
    fun clear() = threads.clear()
}

internal class CodexConversation {
    val items = linkedMapOf<String, TimelineItem>()
    var cursor: String? = null
    var hasOlderPages = false
    private val consumed = hashSetOf<String>()

    /** Preserve the live version and position when adjacent pages overlap.
     * Refuse cursor cycles before mutating anything, so retry uses the same boundary. */
    fun prepend(requested: String, page: List<TimelineItem>, next: String?): List<TimelineItem> {
        check(next == null || (next != requested && next !in consumed)) { "读到重复的历史记录，请刷新会话。" }
        val newRows = page.filter { it.id.isNotBlank() && it.id !in items }.distinctBy { it.id }
        if (newRows.isNotEmpty()) {
            val current = items.values.toList()
            items.clear()
            for (row in newRows) items[row.id] = row
            for (row in current) items[row.id] = row
        }
        consumed += requested
        hasOlderPages = true
        cursor = next
        return newRows
    }

    // A Room read can finish after a network read takes its baseline. Its rows
    // are placeholders, never new wire events. Even an empty server page wins.
    private var cachedWindow: Map<String, TimelineItem>? = emptyMap()

    fun restoreWindow(rows: List<TimelineItem>): Boolean {
        if (cachedWindow == null || items.isNotEmpty() || rows.isEmpty()) return false
        cachedWindow = rows.associateBy { it.id }
        items.putAll(checkNotNull(cachedWindow))
        return true
    }

    /** Retain an explicitly paged prefix only across a proven overlapping boundary. */
    fun latest(page: List<TimelineItem>, next: String?, baseline: Map<String, TimelineItem>) {
        val boundary = page.firstOrNull()?.id
        val preserve = hasOlderPages && next != null && boundary in items
        val older = if (preserve) items.values.takeWhile { it.id != boundary } else emptyList()
        val before = if (baseline.isEmpty()) cachedWindow ?: baseline else baseline
        applyHistorySnapshot(items, older + page, before)
        cachedWindow = null
        if (!preserve) {
            consumed.clear()
            cursor = next
            hasOlderPages = false
        }
    }
    var queue: List<QueuedMessage> = emptyList()
        private set
    var queueRevision = 0L
        private set

    fun beginQueueRead() = ++queueRevision
    fun applyQueue(stamp: Long, rows: List<QueuedMessage>): Boolean {
        if (stamp != queueRevision) return false
        queue = rows
        return true
    }

    /** Fence snapshots taken before this native write. */
    fun queued(row: QueuedMessage) {
        queueRevision++
        if (items.values.none { it.kind == "userMessage" && it.clientId == row.clientId })
            queue = (queue + row).distinctBy { it.clientId.ifBlank { it.id } }
    }

    fun removeQueued(id: String) {
        queueRevision++
        queue = queue.filterNot { it.id == id }
    }

    fun invalidateQueue() {
        queueRevision++
        queue = emptyList()
    }

    var revision = 0L
        private set
    private val completed = linkedSetOf<String>()
    private val changes = linkedMapOf<String, String>()
    var turnId: String = ""
        private set
    var running: Boolean = false
        private set
    private var stopAcknowledged = false
    var stopping: String? = null
        private set
    val diff get() = changes[turnId].orEmpty()
    val previousDiffs get() = changes.filterKeys { it != turnId }

    fun disconnected() {
        revision++
        queueRevision++
        stopping = null
        running = false
        queue = emptyList()
    }

    /** An event or a turn/start ACK cannot revive a completed turn. */
    fun started(id: String): Boolean {
        if (id.isBlank() || id in completed) return false
        if (turnId != id) {
            if (turnId.isNotBlank()) retire(turnId)
            stopping = null
        }
        revision++
        turnId = id
        running = true
        return true
    }

    fun finished(id: String): Boolean {
        if (id.isBlank()) return false
        retire(id)
        if (turnId.isNotBlank() && turnId != id) return false
        revision++
        turnId = id
        running = false
        stopping = null
        return true
    }

    private fun retire(id: String) {
        completed.add(id)
        if (completed.size > 128) completed.remove(completed.first())
    }

    /** Apply the latest-turn read only if no newer event won while the read was in flight. */
    fun restore(id: String, status: String, atRevision: Long): Boolean {
        if (atRevision != revision) return false
        if (id.isBlank()) return !running
        if (status == "inProgress") {
            if (!started(id)) return false
            // A read started after the ACK proved the same turn is still active.
            if (stopAcknowledged && stopping == id) stopping = null
            return true
        }
        if (status !in setOf("completed", "failed", "interrupted")) return false
        if (id != turnId && id in completed) return false
        if (turnId != id && turnId.isNotBlank()) retire(turnId)
        turnId = id
        return finished(id)
    }

    fun changed(id: String, text: String) {
        if (id.isBlank()) return
        if (text.isBlank()) changes.remove(id) else changes[id] = text
        while (changes.size > 8) changes.remove(changes.keys.first { it != turnId })
    }

    fun beginStop(id: String): Boolean {
        if (id.isBlank() || stopping != null || (turnId.isNotEmpty() && (id != turnId || !running))) return false
        stopAcknowledged = false
        stopping = id
        return true
    }
    fun acknowledgeStop(id: String): Boolean {
        if (stopping != id) return false
        stopAcknowledged = true
        revision++ // An older snapshot must not release the latch.
        return true
    }
    fun stopFailed(id: String) { if (stopping == id) stopping = null }

    fun item(raw: TimelineItem, anchors: List<String>?) {
        if (raw.id.isBlank()) return
        val previous = items[raw.id]
        val next = raw.copy(
            timestampMs = raw.timestampMs.takeIf { it > 0 } ?: previous?.timestampMs ?: 0,
            clientId = raw.clientId.ifBlank {
                previous?.takeIf { it.kind == "userMessage" && raw.kind == "userMessage" }?.clientId.orEmpty()
            })
        if (raw.kind == "userMessage" && previous == null && anchors != null) {
            val before = items.values.toList()
            val positions = anchors.toSet()
            val split = before.indexOfLast { it.id in positions } + 1
            items.clear()
            before.take(split).forEach { items[it.id] = it }
            items[next.id] = next
            before.drop(split).forEach { items[it.id] = it }
        } else items[next.id] = next
    }

    fun delta(id: String, kind: String, text: String, turn: String = "") {
        if (id.isBlank()) return
        val old = items[id] ?: TimelineItem(id, kind, "")
        if (old.status == "completed") return
        val length = maxOf(old.text.length, old.originalLength) + text.length
        items[id] = old.copy(text = boundedText(old.text + text), turnId = turn.ifBlank { old.turnId },
            originalLength = length.takeIf { it > MAX_ITEM_TEXT } ?: 0)
    }
}

/** Immutable identity of an editor submission. The same text can be typed again deliberately. */
internal data class CodexSubmission(
    val clientId: String, val text: String, val revision: String,
    val attachmentIds: Set<String>, val submittedAt: Long, val fromQueue: Boolean = false,
    val queued: Boolean = false, val verbatim: Boolean = true
) {
    val photos get() = attachmentIds.takeIf { it.isNotEmpty() }?.let { MessagePhotos(it.toList(), text) }

    fun receipt() = obj("clientId" to clientId, "text" to text, "draftRevision" to revision,
        "submittedAtMs" to submittedAt, "imagePaths" to JSONArray(attachmentIds.map(ImagePolicy::codexPath))).apply {
        if (fromQueue) put("fromQueue", true)
        if (queued) put("queued", true)
        if (verbatim) put("verbatim", true)
    }

    fun ownsDraft(current: String, currentRevision: String) =
        !fromQueue && revision.isNotBlank() && revision == currentRevision &&
            text == (if (verbatim) current else current.trim())

    fun remaining(attachments: List<ChatAttachment>) = if (fromQueue) attachments else attachments.filterNot { it.id in attachmentIds }

    fun confirmed(items: Collection<TimelineItem>, queue: List<QueuedMessage>, recovered: Set<String>) =
        clientId.isNotBlank() && (clientId in recovered ||
            items.any { it.kind == "userMessage" && it.clientId == clientId } || queue.any { it.clientId == clientId })

    companion object {
        fun restore(raw: JSONObject): CodexSubmission {
            val ids = raw.optJSONArray("imagePaths").strings().mapNotNull { path ->
                val id = path.removePrefix("/tmp/pockethelm-img-").removeSuffix(".jpg")
                id.takeIf { it.isNotBlank() && ImagePolicy.codexPath(it) == path }
            }.toSet()
            return CodexSubmission(raw.string("clientId"), raw.string("text"), raw.string("draftRevision"),
                ids, messageTimestamp(raw.opt("submittedAtMs")), raw.optBoolean("fromQueue"),
                raw.optBoolean("queued"), raw.optBoolean("verbatim"))
        }
    }
}
