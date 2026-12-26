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
    private class PendingDelta(val kind: String, var turnId: String, val text: StringBuilder)
    private val backingItems = linkedMapOf<String, TimelineItem>()
    private val pendingDeltas = LinkedHashMap<String, PendingDelta>()
    val items: LinkedHashMap<String, TimelineItem>
        get() {
            if (pendingDeltas.isNotEmpty()) flushDeltas()
            return backingItems
        }
    var cursor: String? = null
    var hasOlderPages = false
    private val consumed = hashSetOf<String>()

    fun flushDeltas() {
        if (pendingDeltas.isEmpty()) return
        for ((id, delta) in pendingDeltas) {
            val old = backingItems[id] ?: TimelineItem(id, delta.kind, "")
            if (old.status == "completed") continue
            val appended = delta.text.toString()
            val length = maxOf(old.text.length, old.originalLength) + appended.length
            backingItems[id] = old.copy(
                text = boundedText(old.text + appended),
                turnId = delta.turnId.ifBlank { old.turnId },
                originalLength = if (old.originalLength > 0 || length > MAX_ITEM_TEXT) length else 0
            )
        }
        pendingDeltas.clear()
    }

    private fun flushDelta(id: String) {
        val delta = pendingDeltas.remove(id) ?: return
        val old = backingItems[id] ?: TimelineItem(id, delta.kind, "")
        if (old.status == "completed") return
        val appended = delta.text.toString()
        val length = maxOf(old.text.length, old.originalLength) + appended.length
        backingItems[id] = old.copy(
            text = boundedText(old.text + appended),
            turnId = delta.turnId.ifBlank { old.turnId },
            originalLength = if (old.originalLength > 0 || length > MAX_ITEM_TEXT) length else 0
        )
    }

    /** Preserve the live version and position when adjacent pages overlap.
     * Refuse cursor cycles before mutating anything, so retry uses the same boundary. */
    fun prepend(requested: String, page: List<TimelineItem>, next: String?): List<TimelineItem> {
        flushDeltas()
        check(next == null || (next != requested && next !in consumed)) { "读到重复的历史记录，请刷新会话。" }
        val newRows = page.filter { it.id.isNotBlank() && it.id !in backingItems }.distinctBy { it.id }
        if (newRows.isNotEmpty()) {
            val current = backingItems.values.toList()
            backingItems.clear()
            for (row in newRows) backingItems[row.id] = row
            for (row in current) backingItems[row.id] = row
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
        if (cachedWindow == null || backingItems.isNotEmpty() || pendingDeltas.isNotEmpty() || rows.isEmpty()) return false
        cachedWindow = rows.associateBy { it.id }
        backingItems.putAll(checkNotNull(cachedWindow))
        return true
    }

    /** Retain an explicitly paged prefix only across a proven overlapping boundary.
     * Returns true when a previously paged window had to be reset. */
    fun latest(page: List<TimelineItem>, next: String?, baseline: Map<String, TimelineItem>): Boolean {
        flushDeltas()
        val hadOlder = hasOlderPages
        val boundary = page.firstOrNull()?.id
        val preserve = hasOlderPages && next != null && boundary in backingItems
        val older = if (preserve) backingItems.values.takeWhile { it.id != boundary } else emptyList()
        val before = if (baseline.isEmpty()) cachedWindow ?: baseline else baseline
        applyHistorySnapshot(backingItems, older + page, before)
        cachedWindow = null
        if (!preserve) {
            consumed.clear()
            cursor = next
            hasOlderPages = false
        }
        return hadOlder && !preserve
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
        if (raw.id !in backingItems) flushDeltas() else flushDelta(raw.id)
        val previous = backingItems[raw.id]
        if (previous != null && previous.turnId == raw.turnId &&
            previous.status in setOf("completed", "failed", "interrupted", "declined") &&
            (raw.status.isBlank() || processStatusRunning(raw.status))) return
        val next = raw.copy(
            timestampMs = raw.timestampMs.takeIf { it > 0 } ?: previous?.timestampMs ?: 0,
            clientId = raw.clientId.ifBlank {
                previous?.takeIf { it.kind == "userMessage" && raw.kind == "userMessage" }?.clientId.orEmpty()
            })
        if (raw.kind == "userMessage" && previous == null && anchors != null) {
            flushDeltas()
            val before = backingItems.values.toList()
            val positions = anchors.toSet()
            val split = before.indexOfLast { it.id in positions } + 1
            backingItems.clear()
            before.take(split).forEach { backingItems[it.id] = it }
            backingItems[next.id] = next
            before.drop(split).forEach { backingItems[it.id] = it }
        } else backingItems[next.id] = next
    }

    fun delta(id: String, kind: String, text: String, turn: String = "") {
        if (id.isBlank()) return
        val existing = backingItems[id]
        if (existing?.status == "completed") return
        val entry = pendingDeltas.getOrPut(id) { PendingDelta(kind, turn, StringBuilder()) }
        if (turn.isNotBlank()) entry.turnId = turn
        entry.text.append(text)
        // Bound the in-flight delta buffer itself so extreme single-interval bursts stay bounded
        // while preserving insertion order of all earlier pending items.
        if (entry.text.length > MAX_ITEM_TEXT * 2) flushDeltas()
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
