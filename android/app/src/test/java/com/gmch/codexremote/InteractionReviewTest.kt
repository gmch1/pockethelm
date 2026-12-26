package com.gmch.codexremote

import org.junit.Assert.*
import org.junit.Test

class InteractionReviewTest {
    private val approval = PendingApproval("n:1", 1, 1, "fileChange", "t", "turn", "file",
        "", "", "", emptyList(), false, false)
    private val item = TimelineItem("file", "fileChange", "short", turnId = "turn", originalLength = 40, files = listOf(FilePatch("demo","+short")))

    @Test fun onlyTheMatchingCompletedReadUnlocksPositiveDecisions() {
        val ready = UiState(connected = true, selected = SessionInfo("t", "test", "", "", "idle", 0), items = listOf(item))
        val short = item.copy(originalLength = 0)
        val cached = ResumeSnapshot.parse(ResumeSnapshot("host", items = listOf(short)).json()).items.single()
        for (decision in listOf("accept", "acceptForSession")) {
            assertFalse(approval.canDecide(decision, ready, null))
            assertFalse(approval.canDecide(decision, ready.copy(items = emptyList()), item))
            assertFalse(approval.canDecide(decision, ready.copy(items = listOf(item.copy(text = "new"))), item))
            assertFalse(approval.canDecide(decision, ready.copy(items = listOf(item.copy(turnId = "other"))), item))
            assertTrue(approval.canDecide(decision, ready, item))
            assertTrue(approval.canDecide(decision, ready.copy(items = listOf(short)), short))
            assertFalse(approval.canDecide(decision, ready.copy(items = listOf(cached)), cached))
            assertFalse(approval.canDecide(decision, ready.copy(historyCached = true), item))
            assertFalse(approval.canDecide(decision, ready.copy(historyLoading = true), item))
            assertFalse(approval.canDecide(decision, ready.copy(recoveryPhase = RecoveryPhase.Failed), item))
        }
        assertTrue(approval.canDecide("decline", ready.copy(historyCached = true), null))
    }

    @Test fun historyOnlyDeduplicatesTheBodyOfAnUnresolvedHostMessage() {
        val record = QueuedMessage("q", "c", "message", hostRevision = 3, hostState = "unknown")
        val history = listOf(TimelineItem("m","userMessage","message",clientId="c"))
        val row = codexRows(history, emptyList(), listOf(record)).waiting.single()
        assertTrue(row.inHistory)
        assertEquals(record, row.queued)
        assertTrue(codexRows(history, emptyList(), listOf(record.copy(hostState = "waiting"))).waiting.isEmpty())
    }

    @Test fun noticesAndBlockersAreNotLostBehindOtherMessages() {
        val a = QueuedMessage("1", "a", "A", hostState = "paused")
        val b = QueuedMessage("2", "b", "B", hostState = "unknown")
        val c = QueuedMessage("3", "c", "C", hostState = "waiting")
        val state = UiState(queue = listOf(a,b,c), blockedQueues = setOf("s1","s2"))
        assertEquals(b,state.queue.blocker())
        assertEquals(a,listOf(a,c).blocker())
        assertEquals(setOf("s1","s2"),state.pendingThreadIds())
        val removed = state.withQueueSnapshot(listOf(c))
        assertEquals(listOf(a,b),removed.handoffs)
        assertEquals(b,removed.withQueueSnapshot(listOf(c,a)).queueHandoff)
    }

    @Test fun displayNamesCannotChooseUploadDirectories() {
        assertEquals("测试.txt", documentName("测试.txt"))
        assertTrue(documentName("../../file").none { it == '/' })
        assertEquals("document", documentName("..."))
        for (n in 71..96) {
            val safe = documentName("文".repeat(n) + ".txt")
            assertTrue(safe.endsWith(".txt") && safe.toByteArray().size <= 218)
        }
        assertEquals(96, documentName("x".repeat(1024)).length)
        listOf("..",".env","a/b","a\nb","a\\b").forEach { assertFalse(referenceName(it)) }
    }
}
