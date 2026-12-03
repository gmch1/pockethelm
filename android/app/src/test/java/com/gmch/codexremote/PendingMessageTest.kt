package com.gmch.codexremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure reconciliation/display rules for locally-sent messages, shared by both engines. */
class PendingMessageTest {
    private fun outgoing(clientId: String, text: String, state: OutgoingState, receipt: String = "") =
        OutgoingMessage("s1", clientId, text, state, receipt)

    private fun userItem(id: String, clientId: String, text: String) =
        TimelineItem(id, "userMessage", text, "completed", clientId)

    @Test fun `sending bubble is visible before any rpc returns`() {
        val rows = buildChatRows(emptyList(), listOf(outgoing("c1", "任务文本", OutgoingState.SENDING)))
        assertEquals(1, rows.size)
        assertEquals("outgoing-c1", rows[0].key)
        assertEquals("发送中", outgoingStatusLabel(rows[0].outgoing!!))
        assertTrue(rows[0].isUserRow)
    }

    @Test fun `ack receipts never claim the model has read the message`() {
        assertEquals("已接收", outgoingStatusLabel(outgoing("c1", "t", OutgoingState.ACCEPTED)))
    }

    @Test fun `event arriving first shows the message exactly once`() {
        val bubble = outgoing("c1", "任务文本", OutgoingState.ACCEPTED, "已接收")
        val rows = buildChatRows(listOf(userItem("r1", "c1", "任务文本")), listOf(bubble))
        assertEquals(listOf("r1"), rows.map { it.key })
        assertTrue(rows.all { it.outgoing == null })
    }

    @Test fun `queued then formal message never duplicates`() {
        val bubble = outgoing("c1", "任务文本", OutgoingState.QUEUED, "已排队")
        // Queued ack, queue snapshot already contains it: exactly the queue row shows.
        val queued = listOf(QueuedMessage("q1", "c1", "任务文本"))
        assertEquals(listOf("queue-q1"), buildChatRows(emptyList(), listOf(bubble), queued).map { it.key })
        // Formal userMessage arrives while the queue snapshot is still stale: no queue row,
        // no bubble — the history item is the only rendering.
        val rows = buildChatRows(listOf(userItem("r1", "c1", "任务文本")), listOf(bubble), queued)
        assertEquals(listOf("r1"), rows.map { it.key })
    }

    @Test fun `identical text with different ids stays separate`() {
        val rows = buildChatRows(emptyList(), listOf(
            outgoing("c1", "同样的文字", OutgoingState.ACCEPTED),
            outgoing("c2", "同样的文字", OutgoingState.SENDING)))
        assertEquals(listOf("outgoing-c1", "outgoing-c2"), rows.map { it.key })
        // One of them lands in history; only that one is reconciled away.
        val merged = buildChatRows(listOf(userItem("r1", "c1", "同样的文字")),
            listOf(outgoing("c1", "同样的文字", OutgoingState.ACCEPTED),
                outgoing("c2", "同样的文字", OutgoingState.SENDING)))
        assertEquals(listOf("r1", "outgoing-c2"), merged.map { it.key })
    }

    @Test fun `non-user items do not reconcile a pending message`() {
        // A tool/assistant row sharing the command id does not prove the user message landed.
        val tool = TimelineItem("t1", "mcpToolCall", "工具", "completed", "c1")
        val rows = buildChatRows(listOf(tool), listOf(outgoing("c1", "任务文本", OutgoingState.SENDING)))
        assertEquals(2, rows.size)
        assertEquals("outgoing-c1", rows[1].key)
    }

    @Test fun `failure and uncertain labels are distinct`() {
        assertEquals("发送失败", outgoingStatusLabel(outgoing("c1", "t", OutgoingState.FAILED)))
        assertEquals("结果待确认", outgoingStatusLabel(outgoing("c1", "t", OutgoingState.UNCERTAIN)))
    }

    @Test fun `reconcile list only trusts userMessage and queue client ids`() {
        val pending = listOf(outgoing("c1", "t", OutgoingState.ACCEPTED), outgoing("c2", "t", OutgoingState.SENDING))
        assertEquals(listOf("c1"), reconcileOutgoingList(pending, setOf("c2"), emptySet()).map { it.clientId })
        assertEquals(emptyList<String>(), reconcileOutgoingList(pending, emptySet(), setOf("c1", "c2")).map { it.clientId })
    }

    @Test fun `failed bubble keeps text and is not dropped by unknown ids`() {
        val failed = outgoing("c1", "会被拒绝的消息", OutgoingState.FAILED)
        val rows = buildChatRows(listOf(userItem("r1", "other", "别的消息")), listOf(failed))
        assertTrue(rows.any { it.outgoing == failed })
        assertFalse(outgoingStatusLabel(failed).contains("待确认"))
    }
    @Test fun `failed attempts stay before later successful messages and replies`() {
        val old = userItem("old", "old-command", "earlier")
        val failed = outgoing("failed", "same", OutgoingState.FAILED).copy(precedingItemIds = listOf("old"))
        val success = userItem("new", "new-command", "same")
        val reply = TimelineItem("reply", "agentMessage", "answer")
        assertEquals(listOf("old", "outgoing-failed", "new", "reply"),
            buildChatRows(listOf(old, success, reply), listOf(failed)).map { it.key })
        assertEquals(listOf("outgoing-failed", "new", "reply"),
            buildChatRows(listOf(success, reply), listOf(failed)).map { it.key })
    }
    @Test fun `empty history failures retain order and uncertain stays protected`() {
        val a = outgoing("a", "same", OutgoingState.FAILED).copy(precedingItemIds = emptyList())
        val b = a.copy(clientId = "b")
        val uncertain = a.copy(clientId = "unknown", state = OutgoingState.UNCERTAIN)
        val items = listOf(userItem("success", "accepted", "same"))
        assertEquals(listOf("outgoing-a", "outgoing-b", "outgoing-unknown", "success"),
            buildChatRows(items, listOf(a,b,uncertain)).map { it.key })
    }
    @Test fun acceptedReceiptKeepsItsSubmissionPositionBeforeTheAnswer() {
        val previous = userItem("prior", "prior-client", "earlier")
        val accepted = outgoing("c1", "question", OutgoingState.ACCEPTED).copy(precedingItemIds = listOf("prior"))
        val answer = TimelineItem("answer", "agentMessage", "done")
        assertEquals(listOf("prior", "outgoing-c1", "answer"), buildChatRows(listOf(previous, answer), listOf(accepted)).map { it.key })
        assertEquals(listOf("outgoing-c1", "answer"), buildChatRows(listOf(answer), listOf(accepted)).map { it.key })
    }
    @Test fun verifiedOffWindowMessageUsesFormalBubbleAndDeduplicatesWhenPageArrives() {
        val formal = userItem("server-user", "c1", "question")
        val accepted = outgoing("c1", "question", OutgoingState.ACCEPTED).copy(precedingItemIds = emptyList(), confirmedItem = formal)
        val answer = TimelineItem("answer", "agentMessage", "done")
        val rows = buildChatRows(listOf(answer), listOf(accepted))
        assertEquals(listOf("server-user", "answer"), rows.map { it.key })
        assertNull(rows.first().outgoing)
        assertEquals(formal, rows.first().item)
        assertEquals(2, buildChatRows(listOf(formal, answer), listOf(accepted)).size)
        assertEquals(2, buildChatRows(listOf(formal.copy(clientId = ""), answer), listOf(accepted)).size)
    }

}
