package com.gmch.codexremote

import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.engines.dsh.DshEngineClient
import com.gmch.codexremote.engines.dsh.DshTurnResult
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class DshEngineClientTest {
    private val origin = EngineOrigin("env", "dsh", "acp-v1")

    /** Fake ACP service: records wire order, holds prompt responses behind a gate. */
    private inner class AcpFake : RpcEndpoint {
        val order = mutableListOf<String>()
        val methods = mutableListOf<String>()
        val params = mutableListOf<JSONObject>()
        var concurrentPrompts = 0
        var maxConcurrentPrompts = 0
        var promptGate: CompletableDeferred<Unit> = CompletableDeferred()
        var promptResponse: JSONObject = JSONObject().put("stopReason", "end_turn")
        var promptError: Exception? = null
        var failNextWrite = false
        val notifications = mutableListOf<Pair<String, JSONObject>>()
        var nextFakeId = 0
        override suspend fun writeNotification(method: String, params: JSONObject) {
            notifications += method to params
        }
        override suspend fun call(method: String, params: JSONObject, timeout: Long,
            onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
            if (failNextWrite && method == "session/prompt") { failNextWrite = false; throw IOException("pipe broken") }
            methods += method; this.params += params; order += "wire:$method"
            return when (method) {
                "initialize" -> obj("protocolVersion" to 1, "agentInfo" to obj("name" to "deepseek-harness-acp", "version" to "0.0.1"),
                    "agentCapabilities" to obj("promptCapabilities" to obj("image" to true),
                        "sessionCapabilities" to obj("close" to obj(), "list" to obj(), "resume" to obj())))
                "session/list" -> when {
                    params.optString("cursor") == "!!bad!!" -> throw RpcException(-32602, "Invalid params: session/list cursor is invalid")
                    params.has("cursor") -> obj("sessions" to JSONArray().put(obj("sessionId" to "s2", "cwd" to "/two")))
                    else -> obj("sessions" to JSONArray().put(obj("sessionId" to "s1", "cwd" to "/one")),
                        "nextCursor" to "page-2")
                }
                "session/new" -> obj("sessionId" to "new-1", "configOptions" to configOptions())
                "session/prompt" -> {
                    concurrentPrompts++; maxConcurrentPrompts = maxOf(maxConcurrentPrompts, concurrentPrompts)
                    nextFakeId++
                    try {
                        onDispatched?.invoke("fake-id-$nextFakeId")
                        promptGate.await()
                        promptError?.let { throw it }
                        promptResponse
                    } finally { concurrentPrompts-- }
                }
                "session/close" -> obj()
                "session/resume" -> obj("configOptions" to configOptions())
                "session/set_config_option" -> obj("configOptions" to configOptions(
                    modelValue = if (params.optString("value").contains("v4-pro")) params.optString("value") else "[\"qwen-token-plan-cn\",\"deepseek-v4.1-flash-1017\"]"))
                else -> error("Unexpected RPC $method")
            }
        }
        fun releasePrompts() { promptGate.complete(Unit) }
    }

    private fun configOptions(modelValue: String = "[\"qwen-token-plan-cn\",\"deepseek-v4.1-flash-1017\"]") = JSONArray()
        .put(obj("id" to "model", "currentValue" to modelValue, "options" to JSONArray()
            .put(obj("group" to "qwen-token-plan-cn", "name" to "qwen-token-plan-cn", "options" to JSONArray()
                .put(obj("value" to modelValue, "name" to "Flash"))
                .put(obj("value" to "[\"qwen-token-plan-cn\",\"deepseek-v4-pro\"]", "name" to "V4 Pro"))))))
        .put(obj("id" to "reasoning_effort", "currentValue" to "", "options" to JSONArray()
            .put(obj("value" to "", "name" to "Provider default"))
            .put(obj("value" to "high", "name" to "High"))))

    private fun adapter(fake: AcpFake, outcomes: MutableList<Pair<String, DshTurnResult>>): DshEngineClient =
        DshEngineClient(origin, fake, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)) { _, id, result ->
            synchronized(outcomes) { outcomes += id to result }
        }

    private fun ref(id: String, cwd: String = "/one") = EngineSessionRef(origin, id, cwd)

    @Test fun handshakeValidatesProtocolVersionAndParsesCapabilities() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val hello = client.handshake()
        assertEquals(1, hello.protocolVersion); assertEquals("0.0.1", hello.agentVersion); assertTrue(hello.imagePrompt)
        val bad = AcpFake()
        // A mismatched server answers a different protocolVersion.
        val mismatch = object : RpcEndpoint by bad {
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject =
                if (method == "initialize") obj("protocolVersion" to 2) else bad.call(method, params, timeout, onResult, onDispatched)
        }
        val error = runCatching { DshEngineClient(origin, mismatch, CoroutineScope(SupervisorJob()), { _, _, _ -> }).handshake() }.exceptionOrNull()
        assertTrue("expected a loud handshake failure: $error", error is IllegalStateException)
    }

    @Test fun listPagesPassCursorThroughAndKeepServerOrder() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val first = client.sessions()
        assertEquals(listOf("s1"), first.items.map { it.ref.nativeId })
        assertEquals("/one", first.items.single().cwd); assertEquals("one", first.items.single().title)
        assertEquals(0L, first.items.single().updatedAtMillis)
        assertEquals("page-2", first.next!!.token)
        val second = client.sessions(SessionQuery(first.next))
        assertEquals("page-2", fake.params.last().optString("cursor"))
        assertEquals(listOf("s2"), second.items.map { it.ref.nativeId }); assertNull(second.next)
    }

    @Test fun invalidCursorErrorPassesThroughUnchanged() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val error = runCatching { client.sessions(SessionQuery(SessionCursor(origin, "!!bad!!"))) }.exceptionOrNull()
        assertTrue(error is RpcException)
        assertEquals(-32602, (error as RpcException).code)
    }

    @Test fun createSendsCwdAndMcpServersAndRequiresAbsolutePath() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val created = client.create(EngineCreateRequest("c1", "/work/demo"))
        assertEquals("new-1", created.session.ref.nativeId)
        assertEquals("/work/demo", fake.params.single().optString("cwd"))
        assertEquals(0, fake.params.single().getJSONArray("mcpServers").length())
        assertEquals(2, created.configOptions.size)
        assertTrue(runCatching { client.create(EngineCreateRequest("c2", "work/demo")) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { client.create(EngineCreateRequest("c3", "/work", title = "自定义")) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun sendPersistsBeforeWireAndReturnsAfterWriteNotAfterTurn() = runBlocking {
        val fake = AcpFake(); val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        val client = adapter(fake, outcomes)
        val receipt = client.send(EngineMessage(ref("s1"), "cmd-1", "回复 ok")) {
            fake.order += "persist"; fake.order += "reset-marker" }
        // Two-phase: the receipt is back while the prompt response is still held.
        assertFalse(fake.promptGate.isCompleted)
        assertEquals("cmd-1", receipt.commandId); assertEquals(ReceiptDelivery.Accepted, receipt.delivery)
        // Review R3: persistence strictly precedes the wire write. Review R13: the
        // per-turn output marker resets at the same point, so no chunk of this turn can
        // land between the write and the reset and be wiped.
        assertEquals(listOf("persist", "reset-marker", "wire:session/prompt"), fake.order.filter { it != "wire:initialize" })
        assertTrue(outcomes.isEmpty())
        fake.releasePrompts()
        withTimeout(3000) { while (synchronized(outcomes) { outcomes.isEmpty() }) delay(10) }
        assertEquals(listOf("cmd-1" to DshTurnResult.Responded("end_turn")), outcomes)
        // Prompt shape follows ACP: content list with one text block.
        val prompt = fake.params.last()
        assertEquals("s1", prompt.optString("sessionId"))
        assertEquals("回复 ok", prompt.getJSONArray("prompt").getJSONObject(0).getString("text"))
        assertEquals("text", prompt.getJSONArray("prompt").getJSONObject(0).getString("type"))
    }

    @Test fun sendFailureBeforeWriteIsDefiniteAndNeverUncertain() = runBlocking {
        // Review R12: a request that never left the device is FAILED, not 待确认.
        val fake = AcpFake().apply { failNextWrite = true }
        val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        val client = adapter(fake, outcomes)
        val error = runCatching { client.send(EngineMessage(ref("s1"), "cmd-1", "hi")) { fake.order += "persist" } }.exceptionOrNull()
        assertTrue(error is IOException)
        withTimeout(3000) { while (synchronized(outcomes) { outcomes.isEmpty() }) delay(10) }
        assertEquals(DshTurnResult.WriteIncomplete("pipe broken"), outcomes.single().second)
    }

    @Test fun sameSessionRejectsConcurrentPromptWhileCrossSessionRunsInParallel() = runBlocking {
        val fake = AcpFake(); val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        val client = adapter(fake, outcomes)
        val first = async { client.send(EngineMessage(ref("s1"), "cmd-1", "one")) { } }
        withTimeout(3000) { while (fake.concurrentPrompts < 1) delay(10) }
        // The server's -32602 guard is mirrored locally before any second frame is written.
        val second = runCatching { client.send(EngineMessage(ref("s1"), "cmd-2", "two")) { } }.exceptionOrNull()
        assertTrue(second!!.message!!.contains("在途"))
        val other = async { client.send(EngineMessage(ref("s2", "/two"), "cmd-3", "three")) { } }
        withTimeout(3000) { while (fake.maxConcurrentPrompts < 2) delay(10) }
        fake.releasePrompts()
        first.await(); other.await()
        assertEquals(2, fake.maxConcurrentPrompts)
        // The locally rejected cmd-2 never reached the wire, so only two outcomes settle.
        withTimeout(3000) { while (synchronized(outcomes) { outcomes.size < 2 }) delay(10) }
        assertEquals(setOf("cmd-1", "cmd-3"), synchronized(outcomes) { outcomes.map { it.first } }.toSet())
    }

    @Test fun rpcRejectionAfterWriteReportsServerMessage() = runBlocking {
        val fake = AcpFake().apply { promptError = RpcException(-32602, "Invalid params: a prompt is already in flight for this session") }
        val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        val client = adapter(fake, outcomes)
        client.send(EngineMessage(ref("s1"), "cmd-1", "hi")) { }
        fake.releasePrompts()
        withTimeout(3000) { while (synchronized(outcomes) { outcomes.isEmpty() }) delay(10) }
        val result = outcomes.single().second
        assertTrue(result is DshTurnResult.Rejected && result.code == -32602 && result.message.contains("already in flight"))
    }

    @Test fun turnErrorAfterWriteDoesNotProveRejection() = runBlocking {
        val fake = AcpFake().apply { promptError = RpcException(-32603, "Internal error: turn failed") }
        val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        adapter(fake, outcomes).send(EngineMessage(ref("s1"), "cmd", "task")) {}
        fake.releasePrompts()
        assertTrue(outcomes.single().second is DshTurnResult.Lost)
    }

    @Test fun interruptSendsJsonRpcCancelForTheInFlightPromptOnly() = runBlocking {
        val fake = AcpFake(); val outcomes = mutableListOf<Pair<String, DshTurnResult>>()
        val client = adapter(fake, outcomes)
        // No in-flight prompt: no cancel surface, and no request is written at all.
        client.interrupt(ref("s1"), "run", "cmd")
        assertTrue(fake.notifications.isEmpty())
        // Dispatch a held prompt, then cancel: the notification must echo its wire id.
        client.send(EngineMessage(ref("s1"), "cmd-1", "count")) { }
        withTimeout(3000) { while (fake.maxConcurrentPrompts < 1) delay(10) }
        client.interrupt(ref("s1"), "run", "cmd")
        assertEquals(1, fake.notifications.size)
        assertEquals("$/cancel_request", fake.notifications.single().first)
        assertEquals("fake-id-1", fake.notifications.single().second.optString("requestId"))
        fake.releasePrompts()
        withTimeout(3000) { while (synchronized(outcomes) { outcomes.isEmpty() }) delay(10) }
    }

    @Test fun closeResumeUseSessionIdOnly() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        client.closeSession(ref("s1"))
        assertEquals("session/close", fake.methods.last())
        val options = client.resume(ref("s1", "/one"))
        assertEquals("session/resume", fake.methods.last())
        assertEquals("/one", fake.params.last().optString("cwd"))
        assertEquals(listOf("model", "reasoning_effort"), options.map { it.id })
    }

    @Test fun setConfigOptionAssertsCurrentValueActuallyMoved() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val applied = client.setConfigOption(ref("s1"), "model", "[\"qwen-token-plan-cn\",\"deepseek-v4-pro\"]")
        assertEquals("[\"qwen-token-plan-cn\",\"deepseek-v4-pro\"]", applied.first { it.id == "model" }.currentValue)
        // A server that ignores the switch fails loudly (v3.2 incident, probe review R2).
        val ignored = runCatching { client.setConfigOption(ref("s1"), "reasoning_effort", "high") }.exceptionOrNull()
        assertTrue(ignored!!.message!!.contains("切换未生效"))
    }

    @Test fun historyIsEmptyAndUnsupportedSurfacesThrowBeforeAnyRpc() = runBlocking {
        val fake = AcpFake(); val client = adapter(fake, mutableListOf())
        val page = client.history(ref("s1"))
        assertTrue(page.items.isEmpty()); assertNull(page.next)
        assertTrue(runCatching { client.history(ref("s1"), HistoryCursor(ref("s1"), "t")) }.exceptionOrNull() is UnsupportedEngineQuery)
        assertTrue(runCatching { client.rename(ref("s1"), "t") }.exceptionOrNull() is UnsupportedEngineQuery)
        assertTrue(runCatching { runBlocking { client.choices() } }.exceptionOrNull() is UnsupportedEngineQuery)
        assertTrue(runCatching { client.projects().sessions.also { } }.isSuccess)
        assertTrue(client.projects().projects.isEmpty())
        // Foreign refs are rejected before any RPC leaves.
        val foreign = ref("s1").copy(origin = origin.copy(engine = "other"))
        assertTrue(runCatching { runBlocking { client.history(foreign) } }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(fake.methods.none { it == "session/resume" || it == "session/close" })
    }

    @Test fun endpointRegistrationMatchesTheDeployedDispatcher() {
        val endpoint = com.gmch.codexremote.engines.BuiltinEndpoints.Dsh
        assertEquals("dsh", endpoint.id)
        assertEquals(com.gmch.codexremote.transport.RpcFraming.JsonLines, endpoint.framing)
        assertEquals("pockethelm-dsh-v1", endpoint.command(com.gmch.codexremote.ConnectionProfile()))
    }
}
