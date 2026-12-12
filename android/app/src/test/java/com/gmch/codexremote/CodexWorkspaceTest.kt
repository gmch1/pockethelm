package com.gmch.codexremote

import com.gmch.codexremote.application.*
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexWorkspaceTest {
    @Test fun diskWindowDuringNetworkReadIsNotAppendedAfterLatestMessages() {
        val c = CodexConversation()
        val baseline = c.items.toMap()
        val old = TimelineItem("old", "agentMessage", "cached")
        val latest = TimelineItem("new", "agentMessage", "latest")
        val live = TimelineItem("live", "agentMessage", "streamed")
        assertTrue(c.restoreWindow(listOf(old)))
        c.item(live, null)
        c.latest(listOf(latest), "older", baseline)
        assertEquals(listOf(latest, live), c.items.values.toList())
        c.latest(emptyList(), null, c.items.toMap())
        assertFalse(c.restoreWindow(listOf(old)))
        assertTrue(c.items.isEmpty())
    }

    @Test fun lateCacheCannotHideAnIncomingDelta() {
        val c = CodexConversation()
        c.delta("live", "agentMessage", "new")
        assertFalse(c.restoreWindow(listOf(TimelineItem("old", "agentMessage", "stale"))))
        assertEquals("new", c.items.values.single().text)
    }

    @Test fun oldCompletionAndDiffCannotOverwriteNewTurn() {
        val c = CodexConversation()
        assertTrue(c.started("A"))
        c.changed("A", "before")
        val stamp = c.revision
        assertTrue(c.started("B"))
        assertFalse(c.finished("A"))
        assertFalse(c.started("A"))
        assertFalse(c.restore("A", "completed", stamp))
        c.changed("A", "after")
        assertEquals("", c.diff)
        assertEquals("after", c.previousDiffs["A"])
        assertTrue(c.running)
        assertEquals("B", c.turnId)
        c.changed("B", "current")
        c.finished("B")
        assertEquals("current", c.diff)
        assertFalse(c.started("B"))
    }

    @Test fun stopLatchBelongsToExactlyOneTurnInOneConversation() {
        val workspace = CodexWorkspace()
        val a = workspace.thread("a")
        val b = workspace.thread("b")
        a.started("t1"); b.started("t1")
        assertFalse(a.beginStop("other"))
        assertTrue(a.beginStop("t1"))
        assertFalse(a.beginStop("t1"))
        assertTrue(b.beginStop("t1"))
        a.started("t2")
        assertTrue(a.beginStop("t2"))
        a.stopFailed("t1")
        assertFalse(a.beginStop("t2"))
        workspace.disconnect()
        assertNull(b.stopping)
        assertFalse(a.running)
    }

    @Test fun editorOwnershipIsIndependentFromTextEqualityAndCachedEvidence() {
        val image = ChatAttachment.new(byteArrayOf(2), "original")
        val next = ChatAttachment.new(byteArrayOf(3), "next")
        val receipt = CodexSubmission("cmd", "same", "v1", setOf(image.id), 1770000000000)
        val restored = CodexSubmission.restore(receipt.receipt())
        assertEquals(receipt, restored)
        assertFalse(restored.ownsDraft("same", "v2"))
        assertTrue(restored.ownsDraft("same", "v1"))
        assertEquals(listOf(next), restored.remaining(listOf(image, next)))
        val wrong = listOf(TimelineItem("id", "agentMessage", "same", clientId = "cmd"),
            TimelineItem("id2", "userMessage", "same", clientId = "other"))
        assertFalse(restored.confirmed(wrong, emptyList(), emptySet()))
        assertTrue(restored.confirmed(wrong, listOf(QueuedMessage("q", "cmd", "same")), emptySet()))
        assertTrue(restored.confirmed(wrong, emptyList(), setOf("cmd")))
    }

    @Test fun nativeQueueMutationsFenceOlderSnapshots() {
        val c = CodexConversation()
        val old = c.beginQueueRead()
        val queued = QueuedMessage("q", "client", "question")
        c.queued(queued)
        assertFalse(c.applyQueue(old, emptyList()))
        assertEquals(listOf(queued), c.queue)
        val beforeRemoval = c.beginQueueRead()
        c.removeQueued("q")
        assertFalse(c.applyQueue(beforeRemoval, listOf(queued)))
        assertTrue(c.queue.isEmpty())
    }

    @Test fun unversionedReceiptNeverOwnsANewerEditor() {
        val old = CodexSubmission.restore(obj("clientId" to "old", "text" to "same"))
        assertFalse(old.ownsDraft("same", "new"))
        assertFalse(old.ownsDraft("same", ""))
    }

    @Test fun queuePagingPreservesMixedInputAndDoesNotExposePaths() = runBlocking {
        val cursors = mutableListOf<String>()
        val rpc = object: RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                assertEquals("thread/queue/list", method)
                val first = !params.has("cursor")
                cursors.add(params.string("cursor"))
                val input = JSONArray().put(imageInput("/tmp/hidden.jpg"))
                if (!first) input.put(obj("type" to "text","text" to "检查")).put(obj("type" to "image","url" to "data:secret"))
                val row = obj("id" to "q$first", "clientUserMessageId" to "c$first", "input" to input)
                return obj("data" to JSONArray().put(row), "nextCursor" to if (first) "opaque" else null)
            }
        }
        val adapter = CodexEngineClient(EngineOrigin("test","codex","one"), rpc, "/test")
        assertEquals(listOf("[图片]", "[图片]\n检查\n[图片]"), adapter.queue(adapter.session("s")).map { it.text })
        assertEquals(listOf("", "opaque"), cursors)
    }

    @Test fun threadWindowsKeepIndependentStreamsThroughNavigation() {
        val workspace = CodexWorkspace()
        val a = workspace.thread("A")
        a.delta("x", "agentMessage", "A")
        workspace.thread("B").delta("x", "agentMessage", "B")
        a.delta("x", "agentMessage", "+")
        assertEquals("A+", workspace.thread("A").items["x"]!!.text)
        assertEquals("B", workspace.thread("B").items["x"]!!.text)
        workspace.clear()
        assertTrue(workspace.thread("A").items.isEmpty())
    }

    @Test fun refreshPreservesPagedPrefixOnlyWithAnOverlappingBoundary() {
        val c = CodexConversation()
        val items = (1..4).map { TimelineItem("$it", "agentMessage", "line $it") }
        items.take(3).forEach { c.item(it, null) }
        c.cursor = "before-1"
        c.hasOlderPages = true
        c.latest(items.drop(1), "before-2", c.items.toMap())
        assertEquals(items, c.items.values.toList())
        assertEquals("before-1", c.cursor)
        val replaced = listOf(TimelineItem("5", "agentMessage", "different window"))
        c.latest(replaced, "before-5", c.items.toMap())
        assertEquals(replaced, c.items.values.toList())
        assertEquals("before-5", c.cursor)
    }

    @Test fun groupedProcessesKeepQuestionAndAnswerBoundaries() {
        val items = listOf("commandExecution", "fileChange", "userMessage", "agentMessage", "mcpToolCall")
            .mapIndexed { i, k -> TimelineItem(i.toString(), k, "row $i") }
        assertEquals(listOf("0","1"), processGroups(buildChatRows(items, emptyList())).getValue("0").map { it.key })
    }
}
