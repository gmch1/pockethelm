package com.gmch.codexremote

import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class EngineWriteContractTest {
    private class Wire(val answer: (String, JSONObject) -> JSONObject) : RpcEndpoint {
        val methods = mutableListOf<String>()
        val params = mutableListOf<JSONObject>()
        override suspend fun call(method: String, params: JSONObject, timeout: Long, onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
            methods += method; this.params += params
            return answer(method, params).also { onResult?.invoke(it) }
        }
        override suspend fun writeNotification(method: String, params: JSONObject) {}
    }
    private fun origin(id: String) = EngineOrigin("env", id, "one")
    private fun attached(runtime: String) = obj("approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"),
        "thread" to obj("id" to "s", "status" to obj("type" to runtime)))
    @Test fun codexRoutesByNativeStateAndPersistsBeforeWrite() = runBlocking {
        for ((runtime, delivery, method) in listOf(Triple("idle", MessageDelivery.Auto, "turn/start"),
            Triple("active", MessageDelivery.Queue, "thread/queue/add"), Triple("active", MessageDelivery.Steer, "turn/steer"))) {
            var persisted = false
            val wire = Wire { name, _ -> if (name == "thread/resume") attached(runtime) else {
                assertTrue(persisted)
                when (name) {
                    "turn/steer" -> obj("turnId" to "run")
                    "thread/queue/add" -> obj("queuedSubmissionId" to "q")
                    else -> obj()
                }
            } }
            val adapter = CodexEngineClient(origin("codex"), wire, "/work")
            val result = adapter.send(EngineMessage(adapter.session("s"), "command", "one", delivery, "run")) { persisted = true }
            assertEquals(listOf("thread/resume", method), wire.methods)
            assertEquals("command", result.commandId)
            assertEquals("command", wire.params.last().string("clientUserMessageId"))
        }
    }
    @Test fun queueRequiresAnAcknowledgementForThisSubmission() = runBlocking {
        val row = obj("id" to "q", "clientUserMessageId" to "client", "hostRevision" to 4, "hostState" to "waiting",
            "input" to textArray("message"))
        var result = obj("queuedSubmission" to row)
        val client = CodexEngineClient(origin("codex"), Wire { method, _ ->
            if (method == "thread/resume") attached("idle") else result
        }, "/work")
        val msg = EngineMessage(client.session("s"), "client", "message", MessageDelivery.Queue)
        val receipt = client.send(msg) {}
        assertEquals(4L, receipt.queued!!.hostRevision)
        assertEquals("waiting", receipt.queued!!.hostState)
        for (invalid in listOf(obj(), obj("queuedSubmission" to row, "queuedSubmissionId" to "other"),
            obj("queuedSubmission" to obj("id" to "q", "clientUserMessageId" to "someone-else")))) {
            result = invalid
            assertTrue(runCatching { client.send(msg) {} }.isFailure)
        }
    }

    @Test fun steerBindsTheTurnAndSendsTheWholeImageInput() = runBlocking {
        val wire = Wire { name, _ -> if (name == "thread/resume") attached("active") else obj("turnId" to "run") }
        val adapter = CodexEngineClient(origin("codex"), wire, "/work")
        val ref = adapter.session("s")
        val path = ImagePolicy.codexPath("0123456789abcdef0123")
        val image = EngineAttachment(ref, path, "photo.jpg", "image/jpeg", 24)
        for (text in listOf("看这里", "")) {
            val receipt = adapter.send(EngineMessage(ref, "client", text, MessageDelivery.Steer, "run",
                attachments = listOf(image))) {}
            assertEquals(ReceiptDelivery.Steered, receipt.delivery)
            assertEquals("turn/steer", wire.methods.last())
            val params = wire.params.last()
            assertEquals("run", params.string("expectedTurnId"))
            assertEquals("s", params.string("threadId"))
            assertEquals(messageInput(text, listOf(path)).toString(), params.getJSONArray("input").toString())
        }
    }

    @Test fun steerNeverFallsBackToStartingOrQueuing() = runBlocking {
        for ((runtime, runId) in listOf("idle" to "run", "active" to "", "active" to "run")) {
            val wire = Wire { name, _ -> if (name == "thread/resume") attached(runtime) else obj("turnId" to "other") }
            val adapter = CodexEngineClient(origin("codex"), wire, "/work")
            val fails = runCatching {
                adapter.send(EngineMessage(adapter.session("s"), "client", "text", MessageDelivery.Steer, runId)) {}
            }
            assertTrue(fails.isFailure)
            assertEquals(if (runtime == "active" && runId.isNotEmpty()) listOf("thread/resume", "turn/steer")
                else listOf("thread/resume"), wire.methods)
        }
    }

    @Test fun codexCreatePersistsNameThenAppliesEffortUsingNativeSchema() = runBlocking {
        val wire = Wire { method, _ -> if (method == "thread/start") attached("idle") else obj() }
        val adapter = CodexEngineClient(origin("codex"), wire, "/work")
        adapter.create(EngineCreateRequest("c", "/work", "[测试] contract", choice = EngineChoice(adapter.origin, model = "cheap", level = "low")))
        assertEquals(listOf("thread/start", "thread/name/set", "thread/settings/update"), wire.methods)
        assertFalse(wire.params.first().has("reasoningEffort"))
        assertEquals("paginated", wire.params.first().string("historyMode"))
        assertEquals("low", wire.params.last().string("effort"))
    }
    @Test fun partialCreateReturnsKnownSessionForManualRecovery() = runBlocking {
        val wire = Wire { method, _ -> if (method == "thread/start") attached("idle") else throw IOException("lost") }
        val adapter = CodexEngineClient(origin("codex"), wire, "/work")
        val error = runCatching { adapter.create(EngineCreateRequest("c", "/work")) }.exceptionOrNull()
        assertTrue(error is EngineCreationUnconfirmed)
        assertEquals(adapter.session("s"), (error as EngineCreationUnconfirmed).session)
        assertEquals(2, wire.methods.size)
    }
    @Test fun codexInspectAttachesBeforeReadingUnloadedHistory() = runBlocking {
        val wire = Wire { method, _ -> if (method == "thread/resume") attached("idle") else obj("data" to org.json.JSONArray()) }
        val adapter = CodexEngineClient(origin("codex"), wire, "/work")
        val snapshot = adapter.inspect(adapter.session("s"))
        assertEquals("thread/resume", wire.methods.first())
        assertEquals(false, snapshot.running)
        assertTrue(snapshot.history.items.isEmpty())
    }
    @Test fun foreignAttachmentFailsBeforeMessageDispatch() = runBlocking {
        val wire = Wire { method, _ ->
            check(method == "thread/resume") { "Unexpected RPC $method" }
            attached("idle")
        }
        val adapter = CodexEngineClient(origin("codex"), wire, "/work")
        val ref = adapter.session("s")
        val message = EngineMessage(ref, "c", "one",
            attachments = listOf(EngineAttachment(ref.copy(nativeId = "foreign"), "/tmp/pockethelm-img-test.jpg", "a.jpg", "image/jpeg", 1)))
        val error = runCatching { adapter.send(message) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(listOf("thread/resume"), wire.methods)
    }

    @Test fun explicitNewTurnNeedsAnIdentifiedReceipt() = runBlocking {
        val client = CodexEngineClient(origin("codex"), Wire { method, _ ->
            if (method == "thread/resume") attached("idle") else obj()
        }, "/work")
        val message = EngineMessage(client.session("s"), "client", "draft", MessageDelivery.Start)
        assertTrue(runCatching { client.send(message) {} }.isFailure)
    }
}
