package com.gmch.codexremote

import com.gmch.codexremote.engines.dsh.*
import org.junit.Assert.*
import org.junit.Test

class DshOutboxTest {
    private fun item(id: String) = DshQueuedItem(id, "text-$id", id.hashCode().toLong())

    @Test fun onlyUnsentDshMessagesCanBeEditedAndOnlyOncePerVersion() {
        val box = DshOutbox()
        box.offer("s", item("A"))
        box.offer("s", item("B"))
        box.offer("s", item("C"))
        assertFalse(box.editQueued("s","A","text-A","unsafe"))
        assertFalse(box.editQueued("s","B","text-B","  "))
        assertTrue(box.editQueued("s","B","text-B","edited"))
        assertFalse(box.editQueued("s","B","text-B","stale"))
        assertEquals(listOf("edited","text-C"),box.queued("s").map { it.text })
        assertEquals("A",box.inFlight("s")?.commandId)
    }

    @Test fun sameSessionIsSerialButCrossSessionRunsConcurrently() {
        // Review R2: guard against reintroducing a global single lock.
        val outbox = DshOutbox()
        val first = outbox.offer("s1", item("c1"))
        assertNotNull(first)
        // Second send on the same session queues instead of dispatching.
        assertNull(outbox.offer("s1", item("c2")))
        assertEquals(listOf("c2"), outbox.queued("s1").map { it.commandId })
        // A different session is independent: it dispatches immediately.
        assertNotNull(outbox.offer("s2", item("c3")))
        assertNotNull(outbox.offer("s3", item("c4")))
    }

    @Test fun completedTurnAutoDequeuesNextItem() {
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1")); outbox.offer("s1", item("c2"))
        val effect = outbox.settle("s1", "c1", DshTurnResult.Responded("end_turn"), sawOutput = true)!!
        assertEquals(DshTurnState.COMPLETED, effect.settlement.state)
        assertEquals("已完成", effect.settlement.receipt)
        assertEquals("c2", effect.nextDispatch!!.item.commandId)
        assertEquals("c2", outbox.inFlight("s1")!!.commandId)
        assertTrue(outbox.queued("s1").isEmpty())
    }

    @Test fun settleMappingFollowsTheReviewedStopReasonTable() {
        data class Row(val result: DshTurnResult, val sawOutput: Boolean,
            val state: DshTurnState, val receipt: String?, val autoDequeue: Boolean)
        val rows = listOf(
            Row(DshTurnResult.Responded("end_turn"), true, DshTurnState.COMPLETED, "已完成", true),
            Row(DshTurnResult.Responded("end_turn"), false, DshTurnState.NO_OUTPUT, "已结束，无输出", false),
            Row(DshTurnResult.Responded("cancelled"), true, DshTurnState.INTERRUPTED, "已中断", false),
            Row(DshTurnResult.Responded("max_tokens"), true, DshTurnState.LENGTH_LIMITED, "输出达到长度上限", false),
            Row(DshTurnResult.Responded("who-knows"), true, DshTurnState.UNCERTAIN, null, false),
            Row(DshTurnResult.Rejected(-32602, "a prompt is already in flight"), true, DshTurnState.FAILED, null, false),
            Row(DshTurnResult.WriteIncomplete("pipe broken"), true, DshTurnState.FAILED, null, false),
            Row(DshTurnResult.Lost("请求超时"), true, DshTurnState.UNCERTAIN, null, false),
        )
        for (row in rows) {
            val settlement = settleDshTurn(row.result, row.sawOutput)
            assertEquals("state for ${row.result}/saw=${row.sawOutput}", row.state, settlement.state)
            assertEquals("autoDequeue for ${row.result}/saw=${row.sawOutput}", row.autoDequeue, settlement.autoDequeue)
            if (row.receipt != null) assertEquals("receipt for ${row.result}/saw=${row.sawOutput}", row.receipt, settlement.receipt)
        }
        assertTrue(settleDshTurn(DshTurnResult.Rejected(-32602, "boom"), true).receipt.contains("-32602"))
    }

    @Test fun queueOnlyContinuesWhenTheCallerAllowsIt() {
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1")); outbox.offer("s1", item("c2"))
        val effect = outbox.settle("s1", "c1", DshTurnResult.Responded("end_turn"), true,
            allowAutoDequeue = false)!!
        assertNull(effect.nextDispatch)
        assertEquals(listOf("c2"), outbox.queued("s1").map { it.commandId })
        // The queued item is not marked in-flight while the caller declined to continue.
        assertNull(outbox.inFlight("s1"))
    }

    @Test fun duplicateAndForeignSettlementsSettleNothing() {
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1"))
        assertNotNull(outbox.settle("s1", "c1", DshTurnResult.Responded("end_turn"), true))
        assertNull(outbox.settle("s1", "c1", DshTurnResult.Responded("end_turn"), true))
        outbox.offer("s2", item("x1"))
        assertNull(outbox.settle("s2", "other", DshTurnResult.Responded("end_turn"), true))
        assertEquals("x1", outbox.inFlight("s2")!!.commandId)
    }

    @Test fun queuedItemsCanBeRemovedAndPromotedLocally() {
        // D11: the dsh queue is client-side only, so row actions need no server surface.
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1")); outbox.offer("s1", item("c2")); outbox.offer("s1", item("c3"))
        assertEquals(listOf("c2", "c3"), outbox.queued("s1").map { it.commandId })
        assertTrue(outbox.promoteQueued("s1", "c3"))
        assertEquals(listOf("c3", "c2"), outbox.queued("s1").map { it.commandId })
        // The in-flight item is not removable or promotable from the queue.
        assertFalse(outbox.promoteQueued("s1", "c1"))
        assertNull(outbox.removeQueued("s1", "c1"))
        assertEquals("c3", outbox.removeQueued("s1", "c3")!!.commandId)
        assertEquals(listOf("c2"), outbox.queued("s1").map { it.commandId })
        assertNull(outbox.removeQueued("s1", "ghost"))
        // Auto-dequeue still hands out the promoted head after the turn completes.
        val effect = outbox.settle("s1", "c1", DshTurnResult.Responded("end_turn"), true)!!
        assertEquals("c2", effect.nextDispatch!!.item.commandId)
    }

    @Test fun pausedQueueKeepsFifoAndExplicitContinueDispatchesHead() {
        // D16 invariant: the wire slot always goes to the OLDEST item — nothing ever
        // leapfrogs a paused queue, and nothing is left silently hanging.
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1")); outbox.offer("s1", item("c2"))
        val effect = outbox.settle("s1", "c1", DshTurnResult.Responded("cancelled"), true)!!
        assertNull(effect.nextDispatch) // cancelled pauses the queue
        // Explicit continue takes the head while idle.
        assertEquals("c2", outbox.dispatchHead("s1")!!.commandId)
        assertEquals(0, outbox.queued("s1").size)
        assertNull(outbox.dispatchHead("s1")) // busy again
        // A fresh send while the head is running queues behind FIFO order.
        assertNull(outbox.offer("s1", item("c3")))
        // Cancel again, then a NEW send must dispatch the OLD head, not itself.
        outbox.settle("s1", "c2", DshTurnResult.Responded("cancelled"), true)
        val dispatch = outbox.offer("s1", item("c4"))
        assertEquals("c3", dispatch!!.item.commandId)
        assertEquals(listOf("c4"), outbox.queued("s1").map { it.commandId })
        // Normal completion resumes FIFO automatically.
        val resumed = outbox.settle("s1", "c3", DshTurnResult.Responded("end_turn"), true)!!
        assertEquals("c4", resumed.nextDispatch!!.item.commandId)
    }

    @Test fun disconnectKeepsInFlightForUncertainMarkingAndFailsUndispatched() {
        val outbox = DshOutbox()
        outbox.offer("s1", item("c1")); outbox.offer("s1", item("c2")); outbox.offer("s1", item("c3"))
        assertEquals("c1", outbox.takeInFlight("s1")!!.commandId)
        // takeInFlight does not consume: the id is still there for dedup checks.
        assertEquals("c1", outbox.inFlight("s1")!!.commandId)
        val drained = outbox.drainUndispatched("s1").map { it.commandId }
        assertEquals(listOf("c2", "c3"), drained)
        // The in-flight item survives draining — its outcome is unknown, not failed.
        assertEquals("c1", outbox.inFlight("s1")!!.commandId)
        outbox.reset()
        assertNull(outbox.inFlight("s1"))
    }
}
