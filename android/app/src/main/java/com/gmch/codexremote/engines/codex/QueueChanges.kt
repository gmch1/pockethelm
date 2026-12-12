package com.gmch.codexremote.engines.codex

import com.gmch.codexremote.*
import org.json.JSONArray
import org.json.JSONObject

/** Refuse lossy reconstruction. Preserve file references, detail and metadata verbatim. */
internal fun editedQueueInput(raw: JSONObject, expected: QueuedMessage, text: String): JSONArray {
    require(QueuedMessage.parse(raw) == expected) { "队列已变化，请重新打开" }
    val source = raw.getJSONArray("input")
    val out = JSONArray()
    if (text.isNotBlank()) out.put(obj("type" to "text", "text" to text))
    for (i in 0 until source.length()) {
        val part = source.getJSONObject(i)
        when (part.string("type")) {
            "text" -> require(i == 0 && part.optJSONArray("text_elements").objects().isEmpty() &&
                part.keys().asSequence().all { it in setOf("text","type","text_elements") }) { "请在电脑编辑带标注的消息" }
            "localImage" -> {
                require(ImagePolicy.idFromPath(part.string("path")) != null) { "图片引用无法保留，请在电脑编辑" }
                out.put(part)
            }
            else -> error("该类型的附件请在电脑编辑")
        }
    }
    require(out.length() > 0) { "不能清空整条消息" }
    return out
}

internal fun movedQueueIds(rows: List<QueuedMessage>, entry: QueuedMessage, direction: Int): List<String> {
    val from = rows.indexOf(entry)
    val to = from + direction
    require(direction in listOf(-1, 1) && from >= 0 && to in rows.indices) { "队列已变化" }
    val ids = rows.map { it.id }.toMutableList()
    require(ids.distinct().size == ids.size && ids.none(String::isBlank))
    java.util.Collections.swap(ids, from, to)
    return ids
}
