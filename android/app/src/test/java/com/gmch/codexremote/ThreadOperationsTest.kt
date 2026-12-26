package com.gmch.codexremote

import com.gmch.codexremote.engines.codex.*
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThreadOperationsTest {
    private val thread = SessionInfo("s","source","/work","", "idle",1)
    private val calls = mutableListOf<String>()
    private var active = true
    private var handle: (String,JSONObject) -> JSONObject = { method, _ -> error(method) }
    private val rpc = object: RpcEndpoint {
        override suspend fun writeNotification(method: String, params: JSONObject) = Unit
        override suspend fun call(method: String, params: JSONObject, timeout: Long,
            onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
            calls += method
            return handle(method,params).also { onResult?.invoke(it) }
        }
    }
    private val ops = ThreadOperations(rpc, thread) { active }
    private val reader = CodexEngineClient(EngineOrigin("e","codex","one"),rpc,"/work")
    private val raw = obj("id" to "q","clientUserMessageId" to "m","input" to
        messageInput("draft",listOf(ImagePolicy.codexPath("0123456789abcdef0123"))))
    private val queued = QueuedMessage.parse(raw)

    @Test fun editsPreserveAttachmentsAndRejectLossyTextChanges() {
        val input = editedQueueInput(raw, queued, "  revised\n")
        assertEquals("  revised\n",input.getJSONObject(0).getString("text"))
        assertEquals(raw.getJSONArray("input").getJSONObject(1).toString(),input.getJSONObject(1).toString())
        raw.getJSONArray("input").getJSONObject(0).put("text_elements", JSONArray().put(obj("placeholder" to "tag")))
        assertTrue(runCatching { editedQueueInput(raw,queued,"edit") }.isFailure)
    }

    @Test fun queueReorderingVerifiesTheWholeListBeforeWriting(): Unit = runBlocking {
        val second = queued.copy(id="b",clientId="B")
        val list = listOf(queued,second)
        assertEquals(listOf("b","q"),movedQueueIds(list,queued,1))
        handle = { method,_ -> assertEquals("thread/queue/list",method); obj("data" to JSONArray().put(raw)) }
        assertTrue(runCatching { reader.changeQueue(reader.session("s"),list,queued,null,1) { true } }.isFailure)
        assertEquals(listOf("thread/queue/list"),calls)
    }

    @Test fun ordinaryInputInheritsExistingPermissions(): Unit = runBlocking {
        handle = { method,p ->
            assertFalse(p.has("sandbox") || p.has("sandboxPolicy") || p.has("approvalPolicy"))
            when (method) {
                "thread/resume" -> obj("thread" to obj("id" to "s","status" to obj("type" to "idle")),
                    "approvalPolicy" to "on-request", "sandbox" to obj("type" to "readOnly"))
                "turn/start" -> obj("turn" to obj("id" to "next", "status" to "inProgress"))
                else -> error(method)
            }
        }
        reader.send(EngineMessage(reader.session("s"),"m","abc",MessageDelivery.Start)) {}
        assertEquals(listOf("thread/resume","turn/start"),calls)
    }

    @Test fun explicitModeRequiresMatchingReadbackAndScope(): Unit = runBlocking {
        handle = { method,params ->
            if (method=="thread/settings/update") {
                assertEquals("readOnly",params.getJSONObject("sandboxPolicy").string("type"))
                obj()
            } else obj("thread" to obj("id" to "s"), "sandbox" to obj("type" to "workspaceWrite"), "approvalPolicy" to "on-request")
        }
        assertTrue(runCatching { ops.mode(AccessMode.Read,null,ModelSettings("test",null,"default")) }.isFailure)
        active = false
        assertTrue(runCatching { ops.clearGoal() }.isFailure)
        assertEquals(2,calls.size)
    }

    @Test fun goalAndForkStayOnTheirSelectedThread(): Unit = runBlocking {
        handle = { method,params ->
            assertEquals("s",params.getString("threadId"))
            when (method) {
                "thread/goal/set" -> {
                    assertEquals("user",params.getString("origin"))
                    assertEquals("paused",params.getString("status"))
                    obj("goal" to obj("objective" to "test","status" to "paused","tokensUsed" to 2))
                }
                "thread/fork" -> obj("thread" to obj("id" to "fork","cwd" to "/work"))
                else -> error(method)
            }
        }
        assertEquals("paused",ops.setGoal(null,"paused",null).status)
        assertEquals("fork",ops.fork("/work","/work").id)
        assertTrue(runCatching { ops.fork("/outside","/work") }.isFailure)
    }

    @Test fun readStateUsesSeenRevisionAndDoesNotRetryConflict(): Unit = runBlocking {
        handle = { method,p ->
            assertEquals("thread/readState/update",method)
            assertEquals("rev",p.getString("expectedRevision"))
            assertEquals("unread",p.getJSONObject("operation").string("type"))
            throw RpcException(-32600,"version conflict")
        }
        assertTrue(runCatching { reader.markRead(thread.copy(readRevision="rev"),false) }.isFailure)
        assertEquals(1,calls.size)
    }

    @Test fun permissionAnswersNeverExceedTheRequestOrTurn() {
        val permission = obj("network" to obj("enabled" to true))
        val p = CodexPrompt.parse(obj("method" to "item/permissions/requestApproval","id" to 4,
            "params" to obj("permissions" to permission,"threadId" to "s","turnId" to "T")),2)!!
        assertFalse(p.canAnswer(emptyMap()))
        val yes = p.response(mapOf("decision" to "允许本轮"))
        assertEquals("turn",yes.string("scope"))
        assertEquals(permission.toString(),yes.getJSONObject("permissions").toString())
        assertEquals(0,p.response(mapOf("decision" to "拒绝")).getJSONObject("permissions").length())
    }

    @Test fun formValuesAreTypedAndConstrained() {
        val schema = obj("type" to "object","required" to JSONArray(listOf("n","tags")),
            "properties" to obj("n" to obj("type" to "integer","minimum" to 1),
                "tags" to obj("type" to "array","items" to obj("enum" to JSONArray(listOf("A","B"))))))
        val p = CodexPrompt.parse(obj("method" to "mcpServer/elicitation/request","id" to "r",
            "params" to obj("mode" to "form","threadId" to "s","requestedSchema" to schema)),1)!!
        val answers = mapOf("n" to "3","tags" to "[\"A\",\"B\"]")
        assertFalse(p.canAnswer(answers+("n" to "0")))
        assertFalse(p.canAnswer(answers+("tags" to "[\"C\"]")))
        val content = p.response(answers).getJSONObject("content")
        assertTrue(content.get("n") is Number)
        assertEquals(2,content.getJSONArray("tags").length())
        assertEquals("decline",p.response(emptyMap(),true).string("action"))
    }

    @Test fun referencesStayUnderProjectAndSkipLinks() = runBlocking {
        handle = { method, _ ->
            if (method == "fs/getMetadata") obj("isDirectory" to true, "isSymlink" to false)
            else obj("entries" to JSONArray().put(obj("fileName" to ".env"))
                .put(obj("fileName" to "link", "isSymlink" to true))
                .put(obj("fileName" to "README.md", "isDirectory" to false)))
        }
        assertEquals(listOf("README.md" to false), ops.entries("/work", listOf("src")))
        assertTrue(runCatching { ops.entries("/work", listOf("..")) }.isFailure)
        assertTrue(runCatching { ops.entries("/other", emptyList()) }.isFailure)
        handle = { _,_ -> obj("isDirectory" to true, "isSymlink" to true) }
        assertTrue(runCatching { ops.entries("/work", listOf("src")) }.isFailure)
    }

    @Test fun approvalRejectsAnotherRevisionOrPartialFileSet() = runBlocking {
        val file = FilePatch("demo", "+old")
        val version = ReviewFile("t","i",file).version
        val preview = TimelineItem("i", "fileChange", "...", turnId = "t", originalLength = 1,
            files = listOf(file.copy(diff = "...", truncated = true, versionOverride = version)))
        suspend fun read(diff: String, clipped: Boolean = false, extra: Boolean = false): String {
            val changes = JSONArray().put(obj("path" to "demo", "diff" to diff, "pockethelmTruncated" to clipped))
            if (extra) changes.put(obj("path" to "other", "diff" to "+other"))
            handle = { _,_ -> obj("data" to JSONArray().put(obj("turnId" to "t", "item" to
                obj("type" to "fileChange", "id" to "i", "changes" to changes)))) }
            return reader.fullItem("s", preview)
        }
        assertTrue(read("+old").endsWith("+old"))
        assertTrue(runCatching { read("+new") }.isFailure)
        assertTrue(runCatching { read("+old", clipped = true) }.isFailure)
        assertTrue(runCatching { read("+old", extra = true) }.isFailure)
    }
}
