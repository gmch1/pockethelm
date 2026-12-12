package com.gmch.codexremote

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

data class CodexOption(val label: String, val description: String)
data class CodexQuestion(val id: String, val title: String, val text: String,
    val options: List<CodexOption>, val allowOther: Boolean, val type: String = "string",
    val required: Boolean = true, val schema: String? = null)

/** Live only. Never persist a prompt or an answer in a thread's draft or history cache. */
data class CodexPrompt(val rawId: Any, val generation: Int, val threadId: String,
    val turnId: String, val title: String, val questions: List<CodexQuestion>, val sent: Boolean = false,
    val permissions: String? = null, val form: Boolean = false) {
    val key = PendingApproval.keyOf(rawId)

    fun canAnswer(values: Map<String, String>): Boolean =
        !sent && questions.isNotEmpty() && values.keys.all { id -> questions.any { it.id == id } } &&
            questions.all { q ->
                val v = values[q.id]
                if (v.isNullOrBlank()) !q.required else runCatching { q.convert(v) }.isSuccess
            }

    fun response(values: Map<String, String>, decline: Boolean = false): JSONObject {
        if (decline) {
            require(form && !sent)
            return obj("action" to "decline")
        }
        require(canAnswer(values)) { "请检查所有问题的回答" }
        if (permissions != null) return obj("scope" to "turn", "permissions" to
            if (values["decision"] == "允许本轮") JSONObject(permissions) else obj())
        val answers = JSONObject()
        for (q in questions) {
            val text = values[q.id]?.takeIf(String::isNotBlank) ?: continue
            answers.put(q.id, if (form) q.convert(text) else obj("answers" to JSONArray().put(text)))
        }
        return if (form) obj("action" to "accept", "content" to answers) else obj("answers" to answers)
    }

    companion object {
        fun parse(message: JSONObject, generation: Int): CodexPrompt? {
            val p = message.optJSONObject("params") ?: return null
            val threadId = p.string("threadId").ifBlank { return null }
            val id = message.opt("id") ?: return null
            if (id !is String && id !is Int && id !is Long) return null
            fun prompt(title: String, questions: List<CodexQuestion> = emptyList()) =
                CodexPrompt(id, generation, threadId, p.string("turnId"), title, questions)
            when (message.string("method")) {
                "item/permissions/requestApproval" -> return permissionPrompt(prompt("权限申请"), p)
                "mcpServer/elicitation/request" -> return mcpPrompt(prompt("工具表单"), p)
                "item/tool/requestUserInput" -> Unit
                else -> return null
            }
            val raw = p.optJSONArray("questions") ?: return prompt("等待输入")
            val questions = raw.objects()
            if (questions.isEmpty() || raw.length() != questions.size || p.string("turnId").isBlank() ||
                questions.any { it.optBoolean("isSecret") }) return prompt("需在电脑处理的输入")
            val fields = questions.map { q ->
                val options = q.optJSONArray("options")
                val choices = options.objects().map { CodexOption(it.string("label"), it.string("description")) }
                if (q.string("id").isBlank() || q.string("question").isBlank() ||
                    choices.any { it.label.isBlank() } || choices.distinctBy { it.label }.size != choices.size ||
                    (options != null && options.length() != choices.size)) return prompt("等待输入")
                CodexQuestion(q.string("id"), q.string("header"), q.string("question"), choices, q.optBoolean("isOther"))
            }
            if (fields.distinctBy { it.id }.size != fields.size) return prompt("等待输入")
            return prompt("等待回答", fields)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexPromptPanel(prompts: List<CodexPrompt>, answer: (CodexPrompt, Map<String, String>, Boolean) -> Unit) {
    var show by remember { mutableStateOf(false) }
    val remaining = prompts.count { !it.sent }
    InteractionBanner(if (remaining == 0) "回答已提交，等待确认" else "有请求需要处理", prompts.size) { show = true }
    if (!show) return
    ModalBottomSheet(onDismissRequest = { show = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            prompts.forEach { prompt ->
                key(prompt.generation, prompt.key, prompt.turnId, prompt.questions) {
                    Text(prompt.title, style = MaterialTheme.typography.titleMedium)
                    when {
                        prompt.sent -> Text("已提交，等待开发机确认")
                        prompt.questions.isEmpty() -> Text("请在电脑端处理此请求，完成后会自动收起。")
                        else -> {
                            val values = remember { mutableStateMapOf<String, String>() }
                            prompt.questions.forEach { q ->
                                if (q.title.isNotBlank()) Text(q.title, color = MaterialTheme.colorScheme.primary)
                                Text(q.text)
                                val selected = values[q.id]
                                if (q.type == "array") {
                                    val selectedValues = selected?.let { JSONArray(it).strings() }.orEmpty()
                                    q.options.forEach { option ->
                                        val checked = option.label in selectedValues
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked, { add ->
                                                val choices = if (add) selectedValues + option.label else selectedValues - option.label
                                                if (choices.isEmpty()) values.remove(q.id) else values[q.id] = JSONArray(choices).toString()
                                            })
                                            Text(option.description.ifBlank { option.label })
                                        }
                                    }
                                } else q.options.forEach { option ->
                                    Row(Modifier.fillMaxWidth().selectable(selected == option.label, role = Role.RadioButton) {
                                        values[q.id] = option.label
                                    }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(selected == option.label, onClick = null)
                                        Column(Modifier.padding(start = 12.dp)) {
                                            Text(option.label)
                                            if (option.description.isNotBlank())
                                                Text(option.description, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                                if (q.options.isEmpty() || q.allowOther) {
                                    OutlinedTextField(selected.orEmpty().takeUnless { v -> q.options.any { it.label == v } }.orEmpty(),
                                        { values[q.id] = it }, label = { Text(if (q.options.isEmpty()) "回答" else "其他回答") },
                                        modifier = Modifier.fillMaxWidth(), maxLines = 5)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (prompt.form) TextButton({ answer(prompt, emptyMap(), true) }) { Text("拒绝请求") }
                                Button({ answer(prompt, values.toMap(), false) }, enabled = prompt.canAnswer(values)) {
                                    Text(if (prompt.permissions != null) "确认权限选择" else "提交回答")
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
