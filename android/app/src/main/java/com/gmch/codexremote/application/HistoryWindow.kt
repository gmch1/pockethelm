package com.gmch.codexremote.application

import com.gmch.codexremote.TimelineItem

/** The server pages raw items, including every tool call. Count real user inputs
 * (including photo-only inputs) and bound the cost of a tool-heavy conversation. */
internal class HistoryWindow private constructor(
    private var questions: Int, private var pages: Int, private var chars: Long
) {
    val needsPage get() = questions > 0 && pages > 0 && chars > 0

    fun accept(items: Collection<TimelineItem>) {
        pages--
        questions -= items.count { it.kind == "userMessage" }
        for (item in items) {
            chars -= item.text.length + item.files.sumOf { it.diff.length.toLong() }
        }
    }

    companion object {
        fun opening(loaded: Collection<TimelineItem>) =
            HistoryWindow(12, 12, 3L * 1024 * 1024).apply { accept(loaded) }
        fun earlier() = HistoryWindow(6, 5, 1536L * 1024)
    }
}
