package com.gmch.codexremote

import org.json.JSONObject

internal const val MAX_ITEM_TEXT = 120_000
data class FilePatch(
    val path: String,
    val diff: String,
    val truncated: Boolean = false,
    val originalLines: Int = 0,
    val versionOverride: String = "",
    val localDigest: String = ""
)

internal fun boundedText(text: String, limit: Int = MAX_ITEM_TEXT): String {
    if (text.length <= limit) return text
    val mark = "\n…【本地预览已截断，省略中间内容】…\n"
    if (limit <= mark.length) return text.takeLast(limit)
    val tail = (limit - mark.length) * 2 / 3
    return text.take(limit - mark.length - tail) + mark + text.takeLast(tail)
}

internal fun commandDetail(j: JSONObject) = buildList {
    add("$ ${j.string("command")}")
    if (j.string("cwd").isNotBlank()) add("工作目录  ${j.string("cwd")}")
    if (!j.isNull("exitCode")) add("退出码  ${j.optInt("exitCode")}")
    if (!j.isNull("durationMs")) add("用时  ${j.optLong("durationMs")} ms")
    add(j.string("aggregatedOutput"))
}.joinToString("\n")

internal fun timelineItemText(type: String, j: JSONObject, imagePath: String = ""): String = when (type) {
    "userMessage" -> j.optJSONArray("content").objects().joinToString("\n", transform = ::imageItemLabel)
    "agentMessage", "plan" -> j.string("text")
    "reasoning" -> j.optJSONArray("summary").strings().joinToString("\n")
    "commandExecution" -> commandDetail(j)
    "imageView" -> "查看图片"
    "imageGeneration" -> when {
        !j.isNull("failure") -> "图片生成失败"
        imagePath.isNotBlank() -> "生成图片"
        j.string("status") == "inProgress" -> "正在生成图片"
        else -> "图片暂不可用"
    }
    "dynamicToolCall" -> listOf(j.string("tool"), j.optJSONArray("contentItems")?.toString().orEmpty()).joinToString("\n")
    "collabAgentToolCall" -> listOf(j.string("tool"), j.string("prompt"), j.opt("agentsStates")?.toString().orEmpty()).joinToString("\n")
    "subAgentActivity" -> "子任务 · ${j.string("agentPath")}\n${j.string("kind")}"
    "functionCallOutput" -> "${j.string("name")}\n${j.opt("output")?.takeUnless { it == JSONObject.NULL } ?: ""}"
    "fileChange" -> j.optJSONArray("changes").objects().joinToString("\n\n") { "${it.string("path")}\n${it.string("diff")}" }
    "mcpToolCall" -> "${j.string("server")} / ${j.string("tool")}\n${j.opt("result")?.takeUnless { it == JSONObject.NULL } ?: ""}${j.opt("error")?.takeUnless { it == JSONObject.NULL } ?: ""}"
    "webSearch" -> "搜索：${j.string("query")}"
    "contextCompaction" -> "上下文整理"
    else -> j.toString(2)
}
