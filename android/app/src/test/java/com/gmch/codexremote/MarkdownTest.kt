package com.gmch.codexremote

import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
    @Test fun replyMarkupBecomesStyledTextAndLists() {
        val blocks = parseMarkdown("已发布 **0.4.35 / 45**。\n\n- 提交：`fdff5132`\n- **未 push**\n\n3. 第三项\n4. 第四项")
        assertTrue(blocks.first().runs.any { it.bold && it.text == "0.4.35 / 45" })
        assertFalse(blocks.flatMap { it.runs }.any { it.text.contains("**") || it.text.contains('`') })
        assertEquals(listOf("", "•", "•", "3.", "4."), blocks.map { it.marker })
        assertTrue(blocks[1].runs.any { it.code && it.text == "fdff5132" })
    }
    @Test fun codeFencesStayLiteralAndTablesHaveHeaderAndCells() {
        val blocks = parseMarkdown("```kotlin\nval text = \"**literal**\"\n```\n\n| 名称 | 状态 |\n| --- | --- |\n| App | **完成** |")
        assertEquals("code", blocks.first().kind)
        assertTrue(blocks.first().code.contains("**literal**"))
        val table = blocks.last()
        assertEquals("table", table.kind); assertEquals(2, table.rows.size)
        assertTrue(table.rows[1][1].any { it.bold })
    }
    @Test fun unclosedStreamingMarkupAndRawHtmlStaySafeAndReadable() {
        assertTrue(parseMarkdown("未完成 **强调").flatMap { it.runs }.joinToString("") { it.text }.contains("强调"))
        assertTrue(parseMarkdown("```\n<script>alert(1)</script>").single().code.contains("<script>"))
        assertNull(safeMarkdownLink("javascript:alert(1)"))
        assertNull(safeMarkdownLink("file:///etc/passwd"))
        assertNull(safeMarkdownLink("intent://x"))
        assertEquals("https://example.com/test", safeMarkdownLink("https://example.com/test"))
        val image = parseMarkdown("![示例](https://example.com/private.png)")
        assertTrue(image.single().runs.any { it.text.contains("[图片]") })
    }
}
