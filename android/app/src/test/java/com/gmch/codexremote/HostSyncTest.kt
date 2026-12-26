package com.gmch.codexremote

import com.gmch.codexremote.application.CodexConversation
import com.gmch.codexremote.application.HostSync
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostSyncTest {
    private val state = MutableStateFlow(UiState(useHost = true, foreground = true, connected = true,
        selected = SessionInfo("s", "test", "", "", "active", 0)))
    private var follows = 0
    private var summaries = 0
    private var reads = 0
    private var failFirst = false
    private val rpc = object : RpcEndpoint {
        override suspend fun call(method: String, params: JSONObject, timeout: Long,
            onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject =
            when (method) {
                "session.follow" -> {
                    follows++
                    obj("watching" to if (failFirst && follows == 1) "other" else params.getString("threadId"))
                }
                "host/blockedQueues" -> {
                    summaries++
                    if (failFirst && summaries == 1) error("offline")
                    obj("threads" to JSONArray().put("s"))
                }
                else -> error(method)
            }
        override suspend fun writeNotification(method: String, params: JSONObject) = Unit
    }

    @Test fun trailingSnapshotAndSessionSwitch() = runBlocking {
        val sync = HostSync(this, state, { rpc }, 60) { reads++ }
        sync.follow("s")
        sync.event("item/agentMessage/delta", "s", 0)
        sync.event("host/changed", "s", 1)
        sync.event("host/changed", "s", 2)
        yield()
        assertEquals(0, reads)
        delay(120)
        assertEquals(1, reads)
        sync.event("host/changed", "s", 2)
        yield()
        assertEquals(1, reads)
        sync.event("item/started", "s", 0)
        sync.event("host/changed", "s", 3)
        state.value = state.value.copy(selected = null)
        sync.follow("")
        delay(100)
        assertEquals(1, reads)
        sync.reset()
    }

    @Test fun failedFollowAndSummaryRecoverWithoutAnotherEvent() = runBlocking {
        failFirst = true
        val sync = HostSync(this, state, { rpc }) { reads++ }
        sync.supportsSummary = true
        try {
            sync.refresh()
            withTimeout(4000) { while (reads == 0 || state.value.blockedQueues.isEmpty()) delay(20) }
            assertEquals(2, follows)
            assertNull(state.value.error)
            assertEquals(2, summaries)
            assertEquals(setOf("s"), state.value.blockedQueues)
            sync.refresh(force = true)
            delay(300)
            assertEquals(3, follows)
            assertEquals(3, summaries)
        } finally { sync.reset() }
    }

    @Test fun foregroundCatchesUp() = runBlocking {
        val sync = HostSync(this, state, { rpc }) { reads++ }
        sync.follow("s")
        yield()
        state.value = state.value.copy(foreground = false)
        sync.event("host/changed", "s", 1)
        yield()
        assertEquals(0, reads)
        state.value = state.value.copy(foreground = true)
        sync.refresh()
        yield()
        assertEquals(1, reads)
        assertEquals(1, follows)
        sync.reset()
    }

    @Test fun lateStartCannotReopenCompletedItemAndRepeatedTextIsValid() {
        val thread = CodexConversation()
        val done = TimelineItem("a", "agentMessage", "done", status = "completed", turnId = "turn")
        thread.latest(listOf(done), null, emptyMap())
        thread.item(done.copy(text = "", status = "inProgress"), null)
        thread.delta("a", "agentMessage", "late", "turn")
        assertEquals("done", thread.items["a"]?.text)
        for (part in listOf("hel", "lo", "lo")) thread.delta("b", "agentMessage", part, "turn")
        assertEquals("hellolo", thread.items["b"]?.text)
    }
}
