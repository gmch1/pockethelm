package com.gmch.codexremote.engines.dsh

/**
 * The single serial send state machine for the dsh engine (P2 design, review R2):
 * one in-flight prompt per session — the server rejects a second with -32602 — while
 * different sessions stay independent. The queue is local only; queued items have
 * never reached the engine, so a disconnect settles them as definite failures, and
 * nothing here is ever replayed automatically.
 */
internal data class DshQueuedItem(val commandId: String, val text: String, val createdAt: Long)

/** What to send next; null means the offer was queued instead of dispatched. */
internal data class DshDispatch(val item: DshQueuedItem)

internal sealed interface DshTurnResult {
    /** session/prompt answered with a stopReason (end_turn / max_tokens / cancelled / …). */
    data class Responded(val stopReason: String) : DshTurnResult
    /** Definite JSON-RPC rejection, e.g. -32602 "a prompt is already in flight". */
    data class Rejected(val code: Int, val message: String) : DshTurnResult
    /** The request frame never left this device — nothing was sent. */
    data class WriteIncomplete(val message: String) : DshTurnResult
    /** The frame was written but the outcome was lost (timeout, transport failure). */
    data class Lost(val message: String) : DshTurnResult
}

internal enum class DshTurnState { COMPLETED, NO_OUTPUT, INTERRUPTED, LENGTH_LIMITED, FAILED, UNCERTAIN }

internal data class DshSettlement(
    val state: DshTurnState,
    val receipt: String,
    /** Only a fully completed turn may auto-continue the queue. */
    val autoDequeue: Boolean,
)

internal data class DshSettleEffect(val settlement: DshSettlement, val nextDispatch: DshDispatch?)

/**
 * Terminal mapping for one dispatched prompt. dsh 0.3 can map blocked or externally aborted
 * turns into end_turn, so a zero-output end_turn is deliberately
 * not called "已完成" (review R4); cancelled and max_tokens pause the queue because
 * the user must decide whether to continue.
 */
internal fun settleDshTurn(result: DshTurnResult, sawOutput: Boolean): DshSettlement = when (result) {
    is DshTurnResult.Rejected -> DshSettlement(DshTurnState.FAILED, "dsh 未接受：${result.code} ${result.message}".trim(), false)
    is DshTurnResult.WriteIncomplete -> DshSettlement(DshTurnState.FAILED, "发送未完成：${result.message}", false)
    is DshTurnResult.Lost -> DshSettlement(DshTurnState.UNCERTAIN, "结果待确认：${result.message}", false)
    is DshTurnResult.Responded -> when (result.stopReason) {
        "end_turn" -> if (sawOutput) DshSettlement(DshTurnState.COMPLETED, "已完成", true)
            else DshSettlement(DshTurnState.NO_OUTPUT, "已结束，无输出", false)
        "cancelled" -> DshSettlement(DshTurnState.INTERRUPTED, "已中断", false)
        "max_tokens" -> DshSettlement(DshTurnState.LENGTH_LIMITED, "输出达到长度上限", false)
        else -> DshSettlement(DshTurnState.UNCERTAIN, "结果待确认（stopReason=${result.stopReason}）", false)
    }
}

internal class DshOutbox {
    private class Box(var inFlight: DshQueuedItem? = null, val queue: ArrayDeque<DshQueuedItem> = ArrayDeque())
    private val boxes = HashMap<String, Box>()

    /**
     * Registers the item and returns the dispatch that owns the wire. When the session
     * is idle the OLDEST queued item is dispatched — a fresh send must never leapfrog a
     * queue left paused by a cancelled/uncertain turn (design review D16).
     */
    fun offer(sessionId: String, item: DshQueuedItem): DshDispatch? = synchronized(boxes) {
        val box = boxes.getOrPut(sessionId) { Box() }
        box.queue.addLast(item)
        if (box.inFlight != null) null
        else { val head = box.queue.removeFirst(); box.inFlight = head; DshDispatch(head) }
    }

    /** Explicit continue for a paused queue: marks the head in-flight and returns it. */
    fun dispatchHead(sessionId: String): DshQueuedItem? = synchronized(boxes) {
        val box = boxes[sessionId] ?: return null
        if (box.inFlight != null) return null
        val head = box.queue.removeFirstOrNull() ?: return null
        box.inFlight = head
        head
    }

    /**
     * Settles the in-flight item under [commandId] (a duplicate or foreign id settles
     * nothing) and hands back the next dispatch when auto-continuing is allowed —
     * the caller only passes [allowAutoDequeue] while connected with the session open,
     * so a popped item can never sit marked in-flight without being sent.
     */
    fun settle(sessionId: String, commandId: String, result: DshTurnResult, sawOutput: Boolean,
        allowAutoDequeue: Boolean = true): DshSettleEffect? = synchronized(boxes) {
        val box = boxes[sessionId] ?: return null
        val current = box.inFlight ?: return null
        if (current.commandId != commandId) return null
        val settlement = settleDshTurn(result, sawOutput)
        box.inFlight = null
        val next = if (settlement.autoDequeue && allowAutoDequeue && box.queue.isNotEmpty()) {
            val item = box.queue.removeFirst()
            box.inFlight = item
            DshDispatch(item)
        } else null
        if (box.inFlight == null && box.queue.isEmpty()) boxes.remove(sessionId)
        DshSettleEffect(settlement, next)
    }

    fun inFlight(sessionId: String): DshQueuedItem? = synchronized(boxes) { boxes[sessionId]?.inFlight }

    fun queued(sessionId: String): List<DshQueuedItem> = synchronized(boxes) { boxes[sessionId]?.queue?.toList() ?: emptyList() }

    /** Sessions with any outbox state (in-flight or queued) — disconnect marking input. */
    fun sessions(): List<String> = synchronized(boxes) { boxes.keys.toList() }

    /** Edit only the exact item shown in the editor, never a dispatched prompt. */
    fun editQueued(sessionId: String, commandId: String, before: String, text: String): Boolean = synchronized(boxes) {
        if (text.isBlank()) return false
        val queue = boxes[sessionId]?.queue ?: return false
        val index = queue.indexOfFirst { it.commandId == commandId && it.text == before }
        if (index < 0) return false
        queue[index] = queue[index].copy(text = text)
        true
    }

    /** Removes a never-dispatched queue item (purely client-side); the in-flight prompt is untouched. */
    fun removeQueued(sessionId: String, commandId: String): DshQueuedItem? = synchronized(boxes) {
        val box = boxes[sessionId] ?: return null
        val item = box.queue.firstOrNull { it.commandId == commandId } ?: return null
        box.queue.remove(item)
        if (box.inFlight == null && box.queue.isEmpty()) boxes.remove(sessionId)
        item
    }

    /** Moves a queued item to the front — it dispatches right after the in-flight turn (design review D11). */
    fun promoteQueued(sessionId: String, commandId: String): Boolean = synchronized(boxes) {
        val box = boxes[sessionId] ?: return false
        val item = box.queue.firstOrNull { it.commandId == commandId } ?: return false
        box.queue.remove(item); box.queue.addFirst(item)
        true
    }

    /** Disconnect handling: the in-flight id stays for the caller's UNCERTAIN marking. */
    fun takeInFlight(sessionId: String): DshQueuedItem? = synchronized(boxes) { boxes[sessionId]?.inFlight }

    /** Never-sent queue items: the caller marks each as a definite local failure. */
    fun drainUndispatched(sessionId: String): List<DshQueuedItem> = synchronized(boxes) {
        val box = boxes[sessionId] ?: return emptyList()
        val drained = box.queue.toList(); box.queue.clear()
        if (box.inFlight == null) boxes.remove(sessionId)
        drained
    }

    fun reset() = synchronized(boxes) { boxes.clear() }
}
