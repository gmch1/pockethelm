package com.gmch.codexremote

import org.json.JSONArray
import org.json.JSONObject

internal fun permissionPrompt(request: CodexPrompt, params: JSONObject): CodexPrompt {
    val permissions = params.optJSONObject("permissions") ?: return request
    if (request.turnId.isBlank() || permissions.length() == 0 ||
        permissions.keys().asSequence().any { it !in setOf("fileSystem", "network") }) return request
    val details = listOf(params.string("reason"), params.string("cwd"), permissions.toString(2))
        .filter(String::isNotBlank).joinToString("\n")
    return request.copy(permissions = permissions.toString(), questions = listOf(
        CodexQuestion("decision", "仅本轮有效", details, listOf(
            CodexOption("拒绝", "不授予额外权限"), CodexOption("允许本轮", "仅授予上面列出的权限")), false)))
}

internal fun mcpPrompt(request: CodexPrompt, params: JSONObject): CodexPrompt {
    if (params.string("mode") != "form") return request
    val schema = params.optJSONObject("requestedSchema") ?: return request
    val fields = schema.optJSONObject("properties") ?: return request
    val required = schema.optJSONArray("required").strings()
    if (fields.length() !in 1..24 || required.any { !fields.has(it) }) return request
    val questions = mutableListOf<CodexQuestion>()
    for (key in fields.keys()) {
        val prop = fields.optJSONObject(key) ?: return request
        val type = prop.string("type")
        if (type !in listOf("boolean", "integer", "number", "array", "string") ||
            prop.optBoolean("isSecret") || prop.optBoolean("writeOnly") || prop.string("format") == "password") return request
        val spec = if (type == "array") prop.optJSONObject("items") ?: return request else prop
        val choices = when {
            type == "boolean" -> listOf(CodexOption("true", "是"), CodexOption("false", "否"))
            spec.has("enum") -> spec.optJSONArray("enum").strings().map { CodexOption(it, "") }
            spec.has("oneOf") || spec.has("anyOf") -> (spec.optJSONArray("oneOf") ?: spec.optJSONArray("anyOf"))
                .objects().map { CodexOption(it.string("const"), it.string("title")) }
            else -> emptyList()
        }
        if ((type == "array" && choices.isEmpty()) || choices.any { it.label.isBlank() }) return request
        questions += CodexQuestion(key, prop.string("title").ifBlank { key }, prop.string("description"), choices,
            false, type, key in required, prop.toString())
    }
    return request.copy(title = "${params.string("serverName")} · ${params.string("message")}", questions = questions, form = true)
}

internal fun CodexQuestion.convert(value: String): Any {
    val rules = schema?.let(::JSONObject)
    val allowed = options.map { it.label }
    if (type == "array") {
        val values = JSONArray(value).strings()
        require(values.all { it in allowed } && values.distinct().size == values.size)
        require(values.size in (rules?.optInt("minItems", 0) ?: 0)..(rules?.optInt("maxItems", allowed.size) ?: allowed.size))
        return JSONArray(values)
    }
    require(value.isNotBlank() && (allowed.isEmpty() || allowOther || value in allowed))
    return when (type) {
        "integer", "number" -> {
            val n: Number = if (type == "integer") value.toLong() else value.toDouble()
            require(n.toDouble().isFinite())
            require(n.toDouble() >= (rules?.optDouble("minimum", -Double.MAX_VALUE) ?: -Double.MAX_VALUE))
            require(n.toDouble() <= (rules?.optDouble("maximum", Double.MAX_VALUE) ?: Double.MAX_VALUE))
            n
        }
        "boolean" -> value.toBooleanStrict()
        else -> {
            require(value.length in (rules?.optInt("minLength", 0) ?: 0)..(rules?.optInt("maxLength", Int.MAX_VALUE) ?: Int.MAX_VALUE))
            value
        }
    }
}
