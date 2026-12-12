package com.gmch.codexremote

import com.gmch.codexremote.application.CodexConversation
import com.gmch.codexremote.application.HistoryWindow
import org.junit.Assert.*
import org.junit.Test

class HistoryWindowTest {
    private fun row(n: Int, kind: String = "userMessage") = TimelineItem(n.toString(), kind, "row $n")

    @Test fun toolsAndProgressDoNotCountAsUserInputs() {
        val raw = (1..98).map { row(it, "commandExecution") } + row(99, "agentMessage") + row(100)
        val window = HistoryWindow.opening(raw)
        assertTrue(window.needsPage)
        window.accept((1..10).map { row(it) })
        assertTrue(window.needsPage)
        window.accept(listOf(row(11).copy(text = "")))
        assertFalse(window.needsPage)
        assertFalse(HistoryWindow.opening((1..12).map { row(it) }).needsPage)
    }

    @Test fun boundedEvenIfNoUserMessagesAreReturned() {
        val open = HistoryWindow.opening(emptyList())
        repeat(11) { assertTrue(open.needsPage); open.accept(emptyList()) }
        assertFalse(open.needsPage)
        val earlier = HistoryWindow.earlier()
        repeat(5) { earlier.accept(emptyList()) }
        assertFalse(earlier.needsPage)
        val large = HistoryWindow.earlier()
        large.accept((1..18).map { row(it, "commandExecution").copy(text = "x".repeat(100000)) })
        assertFalse(large.needsPage)
    }

    @Test fun overlapAndCursorCyclesCannotOverwriteLiveOutput() {
        val c = CodexConversation()
        c.latest(listOf(row(4), row(5)), "c1", emptyMap())
        val added = c.prepend("c1", listOf(row(2),row(2),row(3),row(4).copy(text="stale")), "c2")
        assertEquals(listOf(row(2),row(3)),added)
        assertEquals((2..5).map { row(it) }, c.items.values.toList())
        c.latest(listOf(row(5), row(6)), "c5", c.items.toMap())
        assertEquals("c2", c.cursor)
        for (next in listOf("c1","c2")) {
            assertThrows(IllegalStateException::class.java) { c.prepend("c2",listOf(row(1)),next) }
            assertEquals("c2",c.cursor)
            assertEquals((2..6).map { row(it) },c.items.values.toList())
        }
        c.prepend("c2",listOf(row(1)),null)
        assertNull(c.cursor)
        assertEquals((1..6).map { row(it) },c.items.values.toList())
    }
}
