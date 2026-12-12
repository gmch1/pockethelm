package com.gmch.codexremote

import org.json.JSONObject

internal const val MAX_ITEM_TEXT = 120_000
data class FilePatch(val path: String, val diff: String)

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
