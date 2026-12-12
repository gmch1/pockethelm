package com.gmch.codexremote

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class DirectoryEventTest {
    private val a = SessionInfo("a","A","/a","","active",1,activeTurnId = "t")
    private val s = UiState(selected = a, sessions = listOf(a), draft = "preserve", connected = true)
    @Test fun remoteActionsKeepDraftAndReadRevision() {
        val named = s.applyDirectoryEvent("thread/name/updated",obj("threadId" to "a", "threadName" to "updated"))
        assertEquals("updated", named.selected!!.title)
        val marked = named.applyDirectoryEvent("thread/readState/changed",obj("threadId" to "a",
            "readState" to obj("revision" to "v2","firstUnread" to obj())))
        assertTrue(marked.directory().single().unread)
        assertEquals("v2",marked.selected!!.readRevision)
        val archived = marked.applyDirectoryEvent("thread/archived",obj("threadId" to "a"))
        assertTrue(archived.selected!!.archived)
        assertEquals("preserve",archived.draft)
        assertTrue(archived.sessions.isEmpty())
        val closed = archived.applyDirectoryEvent("thread/closed",obj("threadId" to "a"))
        assertTrue(closed.selected!!.activeTurnId.isEmpty())
    }
    @Test fun pinnedRowsSortFirstAndUnseenRequestsAreReachable() {
        val state = s.copy(pins = setOf("a"), pendingSessions = setOf("outside"))
        assertTrue(state.directory().single().pinned)
        assertTrue("outside" in state.pendingThreadIds())
    }
    @Test fun reconnectStopsAfterBudgetOrManualDisconnect() {
        assertNotNull(reconnectDelay(0,true,false))
        assertNull(reconnectDelay(3,true,false))
        assertNull(reconnectDelay(1,true,true))
        assertNull(reconnectDelay(0,false,false))
    }
    @Test fun contextUsesLastWindowNotAccountTotals() {
        assertEquals(25,ContextUsage.parse(obj("total" to obj("totalTokens" to 10000),
            "last" to obj("totalTokens" to 250),"modelContextWindow" to 1000))?.percentage)
        assertNull(ContextUsage.parse(obj("last" to obj("totalTokens" to 3)))?.percentage)
        assertEquals(false,ModelOption.parse(obj("inputModalities" to JSONArray().put("text"))).acceptsImages)
        assertNull(ModelOption.parse(obj()).acceptsImages)
    }
}
