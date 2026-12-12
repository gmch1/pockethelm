package com.gmch.codexremote

import com.gmch.codexremote.application.CodexConversation
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class CodexInteractionTest {
    private fun request(id: Any, secret: Boolean = false) = obj("id" to id, "method" to "item/tool/requestUserInput",
        "params" to obj("threadId" to "one", "turnId" to "turn", "isBlocking" to true,
            "questions" to JSONArray().put(obj("id" to "target", "header" to "项目", "question" to "选择目标",
                "options" to JSONArray().put(obj("label" to "客户端", "description" to "应用"))))
                .put(obj("id" to "notes", "header" to "补充", "question" to "还有什么要求", "isSecret" to secret))))

    @Test fun typedIdsAndSeparateQuestionsAreValidatedBeforeAnswering() {
        val prompt = CodexPrompt.parse(request(7), 4)!!
        assertNotEquals(prompt.key, CodexPrompt.parse(request("7"), 4)!!.key)
        assertEquals("one", prompt.threadId)
        assertEquals(4, prompt.generation)
        val answers = mapOf("target" to "客户端", "notes" to "保留  空格")
        assertFalse(prompt.canAnswer(answers - "notes"))
        assertFalse(prompt.canAnswer(answers + ("target" to "其他")))
        assertFalse(prompt.copy(sent = true).canAnswer(answers))
        val result = prompt.response(answers).getJSONObject("answers")
        assertEquals("客户端", result.getJSONObject("target").getJSONArray("answers").getString(0))
        assertEquals("保留  空格", result.getJSONObject("notes").getJSONArray("answers").getString(0))
    }

    @Test fun unsupportedAndSensitiveRequestsStayVisibleWithoutAnswerControls() {
        val secret = CodexPrompt.parse(request(4, true), 1)!!
        assertTrue(secret.questions.isEmpty())
        for (method in listOf("mcpServer/elicitation/request", "item/permissions/requestApproval")) {
            val pending = CodexPrompt.parse(request("req").put("method", method), 1)!!
            assertTrue(pending.questions.isEmpty())
            assertFalse(pending.canAnswer(emptyMap()))
        }
    }

    @Test fun onlyExplicitTerminalEvidenceSealsATurn() {
        val c = CodexConversation()
        assertFalse(c.restore("T", "unknown", c.revision))
        assertTrue(c.restore("T", "inProgress", c.revision))
        assertTrue(c.running)
        assertTrue(c.restore("T", "completed", c.revision))
        assertFalse(c.restore("T", "inProgress", c.revision))
        assertFalse(c.running)
    }

    @Test fun acknowledgedStopRequiresFreshReadBeforeManualRetry() {
        val c = CodexConversation()
        c.started("A")
        val earlier = c.revision
        assertTrue(c.beginStop("A"))
        assertTrue(c.acknowledgeStop("A"))
        assertFalse(c.restore("A", "inProgress", earlier))
        assertFalse(c.beginStop("A"))
        assertTrue(c.restore("A", "inProgress", c.revision))
        assertTrue(c.beginStop("A"))
        c.started("B")
        assertFalse(c.acknowledgeStop("A"))
        assertNull(c.stopping)
        assertFalse(c.beginStop("A"))
    }

    @Test fun acknowledgementRequiresAllThreeModelFieldsAndConfirmation() {
        val desired = ModelSettings("model", "high", "default")
        assertTrue(desired.matchesConfirmed(desired))
        assertFalse(desired.matchesConfirmed(desired.copy(confirmed = false)))
        assertFalse(desired.matchesConfirmed(desired.copy(effort = "low")))
        assertFalse(desired.matchesConfirmed(desired.copy(model = "other")))
        assertFalse(desired.matchesConfirmed(desired.copy(tier = "fast")))
        assertEquals(false, ModelSettings.parse(obj("approvalPolicy" to "on-request",
            "sandbox" to obj("type" to "readOnly"))).fullAccess)
        assertEquals(true, ModelSettings.parse(obj("approvalPolicy" to "never",
            "sandboxPolicy" to obj("type" to "dangerFullAccess"))).fullAccess)
        assertNull(ModelSettings.metadata(obj()).fullAccess)
    }
}
