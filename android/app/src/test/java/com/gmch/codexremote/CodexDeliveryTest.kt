package com.gmch.codexremote

import com.gmch.codexremote.application.CodexSubmission
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexDeliveryTest {
    private val answer = TimelineItem("answer", "agentMessage", "最新回复")
    private val queue = (1..5).map { QueuedMessage("q$it", "client$it", "排队 $it") }

    @Test fun waitingRowsCannotBecomeTheLatestAnswerOrQuestion() {
        val rows = codexRows(listOf(answer), emptyList(), queue)
        val transcript = buildChatRows(listOf(answer), rows.outgoing)
        assertEquals(answer, transcript.single().item)
        assertFalse(transcript.any { it.isUserRow })
        assertEquals(queue.map { it.id }, rows.waiting.map { it.id })
    }

    @Test fun pendingThenNativeQueueThenHistoryUsesOneCopy() {
        val local = OutgoingMessage("s", "client1", "排队 1", OutgoingState.SENDING, queueIntent = true)
        val original = codexRows(emptyList(), listOf(local), emptyList())
        assertEquals(local, original.waiting.single().outgoing)
        assertTrue(original.outgoing.isEmpty())
        val native = codexRows(emptyList(), listOf(local), listOf(queue.first()))
        assertEquals(queue.first(), native.waiting.single().queued)
        assertEquals(original.waiting.single().key, native.waiting.single().key)
        val formal = TimelineItem("msg", "userMessage", "排队 1", clientId = local.clientId)
        val complete = codexRows(listOf(formal), listOf(local), queue)
        assertEquals(4, complete.waiting.size)
        assertFalse(complete.waiting.any { it.clientId == local.clientId })
        assertTrue(complete.outgoing.isEmpty())
    }

    @Test fun insertOnlyUsesTheDisplayedHostVersionAndActiveTurn() {
        val item = queue.first().copy(hostState = "waiting", hostRevision = 2)
        val session = SessionInfo("s","demo","/work","","active",1,activeTurnId = "run")
        val state = UiState(useHost = true, connected = true, selected = session, queue = listOf(item))
        assertTrue(state.preferQueue)
        assertTrue(canInsertQueued(state, item, "run"))
        assertTrue(canInsertQueued(state.copy(busy = true), item, "run"))
        assertFalse(canInsertQueued(state, item, "old"))
        assertFalse(canInsertQueued(state, item.copy(hostRevision = 1), "run"))
        assertFalse(canInsertQueued(state.copy(useHost = false), item, "run"))
        assertFalse(canInsertQueued(state.copy(stopping = true), item, "run"))
        assertFalse(canInsertQueued(state.copy(historyCached = true), item, "run"))
        val external = queue.first()
        assertFalse(canInsertQueued(state.copy(queue = listOf(external)), external, "run"))
    }

    @Test fun dequeueBeforeHistoryShowsAnHonestNonActionableHandoff() {
        val item = queue.first()
        val state = UiState(queue = listOf(item))
        val removed = state.withQueueSnapshot(emptyList())
        assertTrue(removed.queue.isEmpty())
        assertEquals(item, removed.queueHandoff)
        assertEquals(item, removed.withQueueSnapshot(emptyList()).queueHandoff)
        val other = TimelineItem("r", "userMessage", item.text, clientId = "other")
        assertEquals(item, removed.copy(items = listOf(other)).withQueueSnapshot(emptyList()).queueHandoff)
        val history = other.copy(clientId = item.clientId)
        assertNull(removed.copy(items = listOf(history)).withQueueSnapshot(emptyList()).queueHandoff)
        assertNull(removed.withQueueSnapshot(listOf(item.copy(id = "native"))).queueHandoff)
        assertEquals(1,codexRows(emptyList(), emptyList(), listOf(item,item.copy(id="new"))).waiting.size)
    }

    @Test fun oldUnconfirmedTransfersCanNeverOwnAnotherDraftOrBeConfirmedByText() {
        val img = ChatAttachment("0123456789abcdef0123", byteArrayOf(1), "test.jpg")
        val old = obj("clientId" to "newID", "draftRevision" to "same", "fromQueue" to true,
            "imagePaths" to org.json.JSONArray(listOf(ImagePolicy.codexPath(img.id))), "text" to "排队 1")
        val copy = CodexSubmission.restore(old)
        assertTrue(copy.fromQueue)
        assertFalse(copy.ownsDraft(copy.text, "same"))
        assertFalse(copy.confirmed(emptyList(), queue, emptySet()))
        assertEquals(listOf(img), copy.remaining(listOf(img)))
        assertEquals(listOf(img.id), copy.photos!!.ids)
    }

    @Test fun receiptKeepsQueueIntentAndExactWhitespaceAcrossRestart() {
        val content = "    pass\n"
        val original = CodexSubmission("id", content, "rev", emptySet(), 1234567890123L, queued = true)
        val restored = CodexSubmission.restore(original.receipt())
        assertEquals(original, restored)
        assertTrue(restored.ownsDraft(content, "rev"))
        assertFalse(restored.ownsDraft(content.trim(), "rev"))
        assertFalse(restored.ownsDraft(content, "edit"))
        val legacy = CodexSubmission.restore(obj("clientId" to "id", "draftRevision" to "rev", "text" to "pass"))
        assertTrue(legacy.ownsDraft(content, "rev"))
    }

    @Test fun waitingReasonsAndNullCapabilityRemainDistinct() {
        val raw = obj("id" to "s", "status" to obj("type" to "active",
            "activeFlags" to org.json.JSONArray(listOf("waitingOnUserInput"))))
        val waiting = SessionInfo.parse(raw)
        assertTrue(waiting.waitingForInput)
        assertNull(waiting.canAcceptDirectInput)
        assertEquals("等待输入", waiting.status)
        val disabled = SessionInfo.parse(raw.put("canAcceptDirectInput", false))
        assertEquals(false, disabled.canAcceptDirectInput)
        assertTrue(runCatching { validateCodexIntent(MessageDelivery.Steer, disabled, "t") }.isFailure)
        assertEquals("等待批准", waiting.copy(activeFlags = setOf("waitingOnApproval")).status)
    }

    @Test fun wireKeepsQueueIntentIfPreviousTurnEndsAndNeverStartsAnExtraTurn(): Unit = runBlocking {
        val methods = mutableListOf<String>()
        var status = "idle"
        val text = "    if ready:\n        pass\n"
        val wire = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                methods += method
                return when (method) {
                    "thread/resume" -> obj("thread" to obj("id" to "s", "status" to obj("type" to status)),
                        "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
                    "thread/queue/add" -> {
                        assertEquals(text, params.getJSONArray("input").getJSONObject(0).getString("text"))
                        obj("queuedSubmission" to obj("id" to "q", "clientUserMessageId" to "c", "input" to params.getJSONArray("input")))
                    }
                    else -> error(method)
                }
            }
        }
        val adapter = CodexEngineClient(EngineOrigin("env", "codex", "one"), wire, "/work")
        val request = EngineMessage(adapter.session("s"), "c", text, MessageDelivery.Queue)
        assertEquals(text, adapter.send(request) {}.queued!!.text)
        assertEquals(listOf("thread/resume", "thread/queue/add"), methods)
        status = "active"
        var persisted = false
        assertTrue(runCatching { adapter.send(request.copy(delivery = MessageDelivery.Start)) { persisted = true } }.isFailure)
        assertFalse(persisted)
        assertEquals(listOf("thread/resume", "thread/queue/add", "thread/resume"), methods)
    }

    @Test fun editorGatesAreSharedByUiAndDispatch() {
        val session = SessionInfo("s","test","/work","","idle",1)
        val ready = UiState(selected=session, draft="任务",connected=true)
        assertNull(ready.deliveryBlock())
        assertNotNull(ready.copy(selected=session.copy(archived=true)).deliveryBlock())
        assertNotNull(ready.copy(editorError="failure").deliveryBlock())
        assertNotNull(ready.copy(attachmentsBusy=true).deliveryBlock())
        assertNotNull(ready.copy(selected=session.copy(canAcceptDirectInput=false)).deliveryBlock())
        assertNotNull(ready.copy(uncertain=obj()).deliveryBlock())
    }
}
