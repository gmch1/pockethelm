package com.gmch.codexremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codex-style inline process rows (任务 2026-11-18-codex-chat-restyle): the leading verb
 * states the outcome, tool calls keep the "状态：标题" colon shape, failures are flagged.
 */
class ProcessRowTest {
    @Test fun commandRowsLeadWithTheVerbAndStripThePrompt() {
        assertEquals("已运行 node --test src/lib", processRowLabel(
            TimelineItem("c", "commandExecution", "$ node --test src/lib\nok", "completed")))
        assertEquals("运行中 pnpm run check", processRowLabel(
            TimelineItem("c", "commandExecution", "$ pnpm run check", "inProgress")))
        assertEquals("失败：make build", processRowLabel(
            TimelineItem("c", "commandExecution", "make build", "failed")))
    }

    @Test fun toolCallRowsUseTheOfficialStatusColonShape() {
        assertEquals("已完成：dsh send · dsh-baton", processRowLabel(
            TimelineItem("t", "mcpToolCall", "dsh send · dsh-baton\n{}", "completed")))
        assertEquals("处理中：dsh wait · dsh-baton", processRowLabel(
            TimelineItem("t", "mcpToolCall", "dsh wait · dsh-baton", "inProgress")))
        // dsh tool rows carry no status until the update lands; the summary still reads.
        assertEquals("dsh send", processRowLabel(
            TimelineItem("t", "mcpToolCall", "dsh send", "")))
        assertEquals("失败：dsh send", processRowLabel(
            TimelineItem("t", "mcpToolCall", "dsh send", "failed")))
    }

    @Test fun fileChangesAndSearchGetTheirOwnVerbsAndUnknownKindsStayVisible() {
        assertEquals("已修改 offline-update.test.mis", processRowLabel(
            TimelineItem("f", "fileChange", "offline-update.test.mis", "completed")))
        assertEquals("修改中 offline-update.test.mis", processRowLabel(
            TimelineItem("f", "fileChange", "offline-update.test.mis", "streaming")))
        assertEquals("已搜索 PocketHelm", processRowLabel(
            TimelineItem("w", "webSearch", "PocketHelm", "completed")))
        // Pre-1.0 drift must stay visible, not crash or vanish.
        assertEquals("已完成：内容", processRowLabel(
            TimelineItem("u", "futureEvent", "内容", "completed")))
        assertEquals("内容", processRowLabel(
            TimelineItem("u", "futureEvent", "内容", "")))
    }

    @Test fun blankSummariesFallBackAndStatusHelpersClassify() {
        assertEquals("执行中…", processRowSummary(""))
        assertEquals("执行中…", processRowSummary("\n \n"))
        assertEquals("make", processRowSummary("$ make", stripPrompt = true))
        assertEquals("$ make", processRowSummary("$ make"))
        // Both the normalized camelCase and the raw snake_case drift count as running.
        assertTrue(processStatusRunning("inProgress"))
        assertTrue(processStatusRunning("STREAMING"))
        assertTrue(processStatusRunning("in_progress"))
        assertTrue(processStatusRunning("InProgress"))
        assertTrue(processStatusFailed("declined"))
        assertFalse(processStatusFailed("completed"))
        assertTrue(reasoningInProgress(TimelineItem("r", "reasoning", "x", "inProgress")))
        assertFalse(reasoningInProgress(TimelineItem("r", "reasoning", "x", "")))
    }

    @Test fun processRowTitlePrefersToolHeadlineAndMapsKnownKinds() {
        assertEquals("dsh send · dsh-baton", processRowTitle("mcpToolCall", "dsh send · dsh-baton\n{}"))
        assertEquals("工具调用", processRowTitle("mcpToolCall", ""))
        assertEquals("执行命令", processRowTitle("commandExecution", "$ make"))
        assertEquals("文件修改", processRowTitle("fileChange", "a.txt"))
        assertEquals("搜索", processRowTitle("webSearch", "q"))
        assertEquals("futureEvent", processRowTitle("futureEvent", "x"))
    }
}
