package com.gmch.codexremote.engines.dsh

import com.gmch.codexremote.TimelineItem
import com.gmch.codexremote.imageItemLabel
import com.gmch.codexremote.objects
import com.gmch.codexremote.string
import org.json.JSONObject

/**
 * Live projection of one session's `session/update` stream into the shared timeline
 * shape. Updates apply in arrival order; chunk kinds accumulate under their messageId
 * and tool rows are updated in place by tool_call_update. Usage/config kinds are not
 * timeline content and are surfaced through [AcpProjection.configOption] instead.
 *
 * Pure JVM code — the notification router owns dispatch by sessionId.
 */
internal class AcpProjection {
    private val items = LinkedHashMap<String, TimelineItem>()
    private var unknownSequence = 0

    /** True once any agent message, thought or tool call arrived since [resetOutputMarker]. */
    var sawOutput = false
        private set

    /** Called when a new prompt is dispatched: the zero-output end_turn defense
     *  judges this turn only, not everything ever seen on the connection. */
    fun resetOutputMarker() { sawOutput = false }

    fun apply(update: JSONObject) {
        when (update.string("sessionUpdate")) {
            "agent_message_chunk" -> {
                sawOutput = true
                append("m:${update.string("messageId")}", "agentMessage", update.optJSONObject("content"))
            }
            "agent_thought_chunk" -> append("t:${update.string("messageId")}", "reasoning", update.optJSONObject("content"))
            "tool_call" -> {
                sawOutput = true
                val id = "c:${update.string("toolCallId")}"
                val title = update.string("title")
                val head = listOfNotNull(title, update.string("kind").takeIf { it.isNotBlank() && it != title }).joinToString(" · ")
                val raw = update.optJSONObject("rawInput")
                items[id] = TimelineItem(id, "mcpToolCall",
                    (if (head.isBlank()) "tool_call" else head) + "\n" + (raw?.toString() ?: ""),
                    mapStatus(update.string("status")))
            }
            "tool_call_update" -> {
                val id = "c:${update.string("toolCallId")}"
                val existing = items[id] ?: return
                val output = update.optJSONArray("content").objects().joinToString("") { block ->
                    val inner = block.optJSONObject("content")
                    when (val type = inner?.string("type").orEmpty()) {
                        "text" -> inner.string("text")
                        "" -> ""
                        else -> "[${type}]"
                    }
                }
                items[id] = existing.copy(text = (existing.text + output).takeLast(120_000),
                    status = mapStatus(update.string("status")).ifBlank { existing.status })
            }
            "config_option_update" -> {}
            "usage_update" -> {}
            else -> {
                // Unknown kinds stay visible as raw single-line cards: pre-1.0 drift must
                // not silently drop content the engine chose to report.
                val kind = update.string("sessionUpdate").ifBlank { "session_update" }
                val id = "u:$unknownSequence:$kind"
                unknownSequence++
                items[id] = TimelineItem(id, kind, update.toString(), "")
            }
        }
    }

    private fun append(key: String, kind: String, content: JSONObject?) {
        val existing = items[key]
        val text = if (content?.string("type") == "text") content.string("text")
            else if (content == null || content.length() == 0) "" else imageItemLabel(content)
        items[key] = (existing ?: TimelineItem(key, kind, "", "")).let {
            it.copy(text = (it.text + text).takeLast(120_000))
        }
    }

    private fun mapStatus(status: String) = when (status) {
        "in_progress" -> "inProgress"
        "completed" -> "completed"
        "failed" -> "failed"
        else -> status.take(24)
    }

    /** Initial reading history cannot contribute output to a newly running prompt. */
    fun restore(history: List<TimelineItem>) {
        if (items.isNotEmpty()) return
        history.forEach { items[it.id] = it }
        unknownSequence = items.size
    }

    fun snapshot(): List<TimelineItem> = items.values.toList()
    fun clear() { items.clear(); sawOutput = false }
}
