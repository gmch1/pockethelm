package com.gmch.codexremote

import com.gmch.codexremote.engines.dsh.AcpProjection
import com.gmch.codexremote.engines.dsh.DshConfigOptions
import com.gmch.codexremote.engines.dsh.DshPermissionRequest
import com.gmch.codexremote.engines.dsh.permissionCancelled
import com.gmch.codexremote.engines.dsh.permissionSelected
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AcpUpdatesTest {
    private fun update(kind: String, vararg pairs: Pair<String, Any?>): JSONObject {
        val json = obj("sessionUpdate" to kind)
        pairs.forEach { (k, v) -> if (v != null) json.put(k, v) }
        return json
    }

    @Test fun messageChunksAccumulatePerMessageIdInArrivalOrder() {
        val projection = AcpProjection()
        projection.apply(update("agent_message_chunk", "messageId" to "m1",
            "content" to obj("type" to "text", "text" to "你")))
        projection.apply(update("agent_thought_chunk", "messageId" to "t1",
            "content" to obj("type" to "text", "text" to "想一下")))
        projection.apply(update("agent_message_chunk", "messageId" to "m1",
            "content" to obj("type" to "text", "text" to "好")))
        val items = projection.snapshot()
        assertEquals(listOf("m:m1" to "agentMessage", "t:t1" to "reasoning"), items.map { it.id to it.kind })
        assertEquals("你好", items[0].text)
        assertEquals("想一下", items[1].text)
        assertTrue(projection.sawOutput)
    }

    @Test fun toolCallCreatesRowAndUpdatePatchesItInPlace() {
        val projection = AcpProjection()
        projection.apply(update("tool_call", "toolCallId" to "call-1", "title" to "bash", "kind" to "execute",
            "status" to "in_progress", "rawInput" to obj("command" to "sleep 1")))
        projection.apply(update("agent_message_chunk", "messageId" to "m1",
            "content" to obj("type" to "text", "text" to "done")))
        projection.apply(update("tool_call_update", "toolCallId" to "call-1", "status" to "completed",
            "content" to JSONArray().put(obj("type" to "content", "content" to obj("type" to "text", "text" to "2\n")))))
        val items = projection.snapshot()
        assertEquals(2, items.size)
        val tool = items.first()
        assertEquals("mcpToolCall", tool.kind)
        assertTrue(tool.text.contains("bash · execute"))
        assertTrue(tool.text.contains("sleep 1"))
        assertTrue(tool.text.endsWith("2\n"))
        assertEquals("completed", tool.status)
        assertEquals("m:m1", items[1].id) // the update did not reorder the timeline
        // An update for an unknown tool id is dropped, never invented.
        projection.apply(update("tool_call_update", "toolCallId" to "ghost", "status" to "completed"))
        assertEquals(2, projection.snapshot().size)
    }

    @Test fun usageAndUnknownKindsDoNotBreakTheStream() {
        val projection = AcpProjection()
        projection.apply(update("usage_update", "used" to 5487, "size" to 1000000))
        assertFalse(projection.sawOutput)
        projection.apply(update("future_kind", "payload" to "x"))
        val items = projection.snapshot()
        assertEquals(1, items.size)
        assertEquals("future_kind", items[0].kind)
        assertTrue(items[0].text.contains("payload"))
    }

    @Test fun outputMarkerIsPerTurnAndResetSurvivesInterleavedChunks() {
        // R13 semantics: the marker resets when a prompt is dispatched (before the frame
        // is written). Chunks of the previous turn arriving before that reset count as
        // the previous turn's output; chunks after it count for the new turn.
        val projection = AcpProjection()
        projection.apply(update("agent_message_chunk", "messageId" to "m1",
            "content" to obj("type" to "text", "text" to "old turn")))
        assertTrue(projection.sawOutput)
        projection.resetOutputMarker()
        assertFalse(projection.sawOutput)
        // Output from before the reset stays in the timeline; only the marker resets.
        assertEquals(1, projection.snapshot().size)
        projection.apply(update("tool_call", "toolCallId" to "c9", "title" to "bash"))
        assertTrue(projection.sawOutput)
        // A zero-output turn after a reset is what the end_turn defense keys on.
        val fresh = AcpProjection()
        fresh.resetOutputMarker()
        fresh.apply(update("usage_update", "used" to 1))
        assertFalse(fresh.sawOutput)
    }

    @Test fun catalogChangeIsACompleteSnapshotIncludingRemovals() {
        val effort = obj("id" to "reasoning_effort", "currentValue" to "high",
            "options" to JSONArray().put(obj("value" to "high", "name" to "High")))
        fun snapshot(items: JSONArray) = DshConfigOptions.snapshot(update("config_option_update", "configOptions" to items))
        val option = snapshot(JSONArray().put(effort))!!.single()
        assertEquals("reasoning_effort", option.id)
        assertEquals("High", option.find("high")!!.label)
        assertTrue(snapshot(JSONArray())!!.isEmpty())
        assertNull(snapshot(JSONArray().put(effort).put(effort)))
        assertNull(snapshot(JSONArray().put(obj())))
        assertNull(DshConfigOptions.snapshot(update("config_option_update", "id" to "model")))
        assertNull(DshConfigOptions.snapshot(update("usage_update")))
    }

    @Test fun groupedModelOptionsParseWithProviderLabels() {
        val options = DshConfigOptions.parse(JSONArray()
            .put(obj("id" to "model", "currentValue" to "[\"p\",\"m1\"]", "options" to JSONArray()
                .put(obj("group" to "p", "name" to "P", "options" to JSONArray()
                    .put(obj("value" to "[\"p\",\"m1\"]", "name" to "M1"))
                    .put(obj("value" to "[\"p\",\"m2\"]", "name" to "M2"))))))
            .put(obj("id" to "reasoning_effort", "currentValue" to "", "options" to JSONArray()
                .put(obj("value" to "", "name" to "Provider default")))))
        val model = options.first { it.id == "model" }
        assertEquals("p", model.groups.single().name)
        assertEquals(listOf("M1", "M2"), model.groups.single().choices.map { it.label })
        assertEquals("M1", model.find(model.currentValue)!!.label)
        // Opaque JSON-array values pass through untouched.
        assertEquals("[\"p\",\"m2\"]", model.groups.single().choices[1].value)
        assertEquals(1, options.first { it.id == "reasoning_effort" }.groups.single().choices.size)
    }

    @Test fun permissionRequestsDecodeAndAnswersEncodePerAcp() {
        val message = obj("jsonrpc" to "2.0", "id" to 7, "method" to "session/request_permission",
            "params" to obj("sessionId" to "s1", "options" to JSONArray()
                .put(obj("optionId" to "allow-once", "name" to "Allow once", "kind" to "allow_once"))
                .put(obj("optionId" to "reject-once", "name" to "Reject", "kind" to "deny_once"))))
        val request = DshPermissionRequest.parse(message)!!
        assertEquals(7, request.rawId)
        assertEquals(listOf("allow-once", "reject-once"), request.options.map { it.optionId })
        val selected = permissionSelected("allow-once").getJSONObject("outcome")
        assertEquals("selected", selected.getString("outcome"))
        assertEquals("allow-once", selected.getString("optionId"))
        // cancelled is a distinct neutral disposition — it is never encoded as a denial.
        val cancelled = permissionCancelled().getJSONObject("outcome")
        assertEquals("cancelled", cancelled.getString("outcome"))
        assertFalse(cancelled.has("optionId"))
        assertNull(DshPermissionRequest.parse(obj("method" to "session/update", "params" to obj())))
        assertNull(DshPermissionRequest.parse(obj("method" to "session/request_permission", "id" to 1,
            "params" to obj("sessionId" to "s1", "options" to JSONArray()))))
    }
}
