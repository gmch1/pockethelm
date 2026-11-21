package com.gmch.codexremote

import org.junit.Assert.*
import org.junit.Test

class ReadingRowsTest {
    @Test fun keepsProcessItemsInlineAndPreservesConversationAnchors() {
        val source = listOf(
            TimelineItem("u", "userMessage", "需求"),
            TimelineItem("r", "reasoning", "摘要"),
            TimelineItem("c", "commandExecution", "$ make\nlong output", "completed"),
            TimelineItem("f", "fileChange", "diff", "failed"),
            TimelineItem("a", "agentMessage", "结论"),
            TimelineItem("p", "plan", "下一步"),
            TimelineItem("t", "mcpToolCall", "details"),
            TimelineItem("unknown", "futureEvent", "must stay visible"))
        val outgoing = OutgoingMessage("s", "pending", "补充", OutgoingState.SENDING)
        val rows = readingRows(buildChatRows(source, listOf(outgoing)))
        // Codex-style inline rows: every process item stays its own row in order.
        assertEquals(listOf("u", "r", "c", "f", "a", "p", "t", "unknown", "outgoing-pending"),
            rows.map { it.key })
        assertTrue(rows.drop(1).dropLast(1).none { it.isUserRow })
        assertEquals(listOf("u", "pending"), rows.filter { it.isUserRow }.map { it.id })
        assertEquals("结论", rows.find { it.key == "a" }?.text)
    }

    @Test fun dropsBlankReasoningAndKeepsQueueVisible() {
        val tool = TimelineItem("c", "commandExecution", "output")
        val queue = listOf(QueuedMessage("q", "cmd", "queued"))
        val rows = readingRows(buildChatRows(listOf(tool), emptyList(), queue))
        assertTrue(rows.last().isUserRow)
        val blank = readingRows(buildChatRows(listOf(TimelineItem("r", "reasoning", ""),
            TimelineItem("a", "agentMessage", "")), emptyList()))
        assertEquals(listOf("a"), blank.map { it.key })
    }

    @Test fun renderKindsRouteServerUserMessagesToTheBubble() {
        // R28: a history userMessage must share the local bubble renderer, never the
        // gray process row; plan rides with agent paragraphs; unknown kinds stay process rows.
        fun rowOf(item: TimelineItem) = readingRows(buildChatRows(listOf(item), emptyList())).single()
        assertEquals("userBubble", chatRowRenderKind(rowOf(TimelineItem("u", "userMessage", "历史消息"))))
        assertEquals("userBubble", chatRowRenderKind(readingRows(buildChatRows(emptyList(),
            listOf(OutgoingMessage("s", "c1", "本地", OutgoingState.SENDING)))).single()))
        assertEquals("userBubble", chatRowRenderKind(readingRows(buildChatRows(emptyList(), emptyList(),
            listOf(QueuedMessage("q", "c1", "排队")))).single()))
        assertEquals("reasoningHeader", chatRowRenderKind(rowOf(TimelineItem("r", "reasoning", "摘要"))))
        assertEquals("agentParagraph", chatRowRenderKind(rowOf(TimelineItem("a", "agentMessage", "结论"))))
        assertEquals("agentParagraph", chatRowRenderKind(rowOf(TimelineItem("p", "plan", "计划"))))
        assertEquals("processRow", chatRowRenderKind(rowOf(TimelineItem("c", "commandExecution", "make", "completed"))))
        assertEquals("processRow", chatRowRenderKind(rowOf(TimelineItem("x", "futureEvent", "内容", ""))))
    }

    @Test fun inPlaceItemUpdatesKeepTheirRenderKey() {
        // R35 regression guard: a tool row updating in place must not remount.
        val first = readingRows(buildChatRows(listOf(TimelineItem("c", "mcpToolCall", "dsh send", "")), emptyList()))
        val second = readingRows(buildChatRows(listOf(
            TimelineItem("c", "mcpToolCall", "dsh send · dsh-baton\n{}", "completed")), emptyList()))
        assertEquals(first.map { it.key }, second.map { it.key })
        assertEquals(listOf("c"), first.map { it.key })
    }

    @Test fun listFiltersComposeAndSortFollowsPrototypeOrdering() {
        fun row(id: String, path: String, updated: Long, status: String = "", title: String = id) =
            WorkspaceSession(id, title, path, path.trimEnd('/').substringAfterLast('/'), status, updated)
        val data = listOf(row("a", "/pocket", 10, "已完成"), row("b", "/reader", 30, "执行中"),
            row("c", "/pocket", 40, "失败"), row("d", "/pocket", 10, "执行中"), row("e", "/store", 0))
        // Newest first across projects; running rows are not pinned, the prototype sorts by time only.
        assertEquals(listOf("c", "b", "a", "d", "e"), selectSessions(data, "", "", false, true).map { it.id })
        assertEquals(listOf("e", "a", "d", "b", "c"), selectSessions(data, "", "", false, false).map { it.id })
        assertEquals(listOf("b", "d"), selectSessions(data, "", "", true, true).map { it.id })
        assertEquals(listOf("c", "a", "d"), selectSessions(data, "", "/pocket", false, true).map { it.id })
        // Search hits title, project name and path; blank rows have no status until data is fresh.
        assertEquals(listOf("b"), selectSessions(data, "reader", "", false, true).map { it.id })
        assertEquals(listOf("c", "a", "d"), selectSessions(data, "pocket", "", false, true).map { it.id })
        assertEquals(listOf("d"), selectSessions(data, "pocket", "/pocket", true, true).map { it.id })
        assertTrue(selectSessions(data, "reader", "/pocket", true, true).isEmpty())
        // Two native workspaces can share a directory without sharing a project filter.
        val identities = listOf(row("one", "/shared", 10).copy(group = "p:one:/shared"),
            row("two", "/shared", 20).copy(group = "p:two:/shared"))
        assertEquals(listOf("one"), selectSessions(identities, "", "p:one:/shared", false, true).map { it.id })
    }

    @Test fun relativeTimeUsesPrototypeSpacingAndYesterday() {
        assertEquals("", relativeActivityTime(0, 100_000))
        assertEquals("刚刚", relativeActivityTime(200_000, 100_000))
        assertEquals("1 分钟", relativeActivityTime(1, 60_001))
        assertEquals("59 分钟", relativeActivityTime(59, 60 * 60_000 + 1))
        assertEquals("2 小时", relativeActivityTime(120, 121 * 60_000))
        assertEquals("昨天", relativeActivityTime(1, 1440 * 60_000 + 30_000))
        assertEquals("3 天", relativeActivityTime(1, 3 * 1440 * 60_000 + 30_000))
    }
}
