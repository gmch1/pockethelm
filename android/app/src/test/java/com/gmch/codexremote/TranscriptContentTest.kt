package com.gmch.codexremote

import com.gmch.codexremote.application.CodexConversation
import com.gmch.codexremote.engines.engineItem
import com.gmch.codexremote.engines.presentationItem
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class TranscriptContentTest {
    @Test fun longMessagesKeepBothEndsThroughStreamingAndCache() {
        val text = "BEGIN" + "文".repeat(130000) + "END"
        val item = TimelineItem.parse(obj("type" to "agentMessage","text" to text,"id" to "a","turnId" to "T"))
        assertEquals(text.length,item.originalLength)
        assertEquals(MAX_ITEM_TEXT,item.text.length)
        val conversation = CodexConversation()
        conversation.item(item,null)
        conversation.delta("a","agentMessage","!")
        val next = conversation.items.getValue("a").engineItem().presentationItem()
        val cached = ResumeSnapshot.parse(ResumeSnapshot("test", items=listOf(next)).json()).items.single()
        assertEquals("T",cached.turnId)
        assertTrue(cached.text.startsWith("BEGIN"))
        assertTrue(cached.text.endsWith("END!"))
        assertEquals(text.length+1,cached.originalLength)
    }

    @Test fun tableLimitsAreLocalAndSurroundingMarkupSurvives() {
        val large = "| A | B |\n|---|---|\n" + (1..270).joinToString("\n") { "| $it | test |" }
        val blocks = parseMarkdown("# 前言\n\n$large\n\n**结束**")
        assertEquals(1,blocks.first().heading)
        assertEquals(256,blocks.first { it.kind=="table" }.rows.size)
        assertTrue(blocks.first { it.kind=="overflow" }.code.contains("270"))
        assertTrue(blocks.last().runs.single().bold)
    }

    @Test fun nativeImagesAndFileReferencesUseAllowedRoots() {
        val paths = ReplyImagePaths("/home/u/projects","/home/u/projects/demo")
        val photo = TimelineItem.parse(obj("type" to "imageGeneration", "savedPath" to "/home/u/.codex/generated_images/a.png"))
        assertEquals("image",chatRowRenderKind(ChatRow("i",item=photo)))
        assertNotNull(paths.resolve(photo.entityId))
        assertNotNull(paths.resolve("/home/u/.local/state/pockethelm/new-task/screenshots/report.png"))
        assertNull(paths.resolve("/home/u/.local/state/pockethelm/connect/screenshots/qr.png"))
        assertNull(paths.document("../outside.txt"))
        assertNull(paths.document(".config/file.txt"))
        assertNull(paths.document("https://example.org/app.apk"))
        val file = parseMarkdown("[下载](artifacts/app.apk)",paths).single { it.kind == "files" }.runs.single().file!!
        assertEquals("/home/u/projects/demo/artifacts/app.apk",file)
        assertTrue(RemoteFile(file, 17_000_000, 1).downloadable)
        assertNotEquals(RemoteFile(file, 3, 1).version,RemoteFile(file, 3, 2).version)
    }

    @Test fun reviewReferencesTrackTheExactPatchAndUnknownOutcomesAreNotSuccess() {
        val raw = obj("type" to "fileChange", "id" to "patch", "turnId" to "abc",
            "changes" to JSONArray().put(obj("path" to "file.kt","diff" to "+a\n-b")))
        val file = reviewFiles(listOf(TimelineItem.parse(raw))).single()
        assertTrue(file.citation(1).contains("-b"))
        assertFalse(staleCitation(file.citation(1), listOf(TimelineItem.parse(raw))))
        assertTrue(staleCitation(file.citation(1), emptyList()))
        assertTrue(staleCitation(file.citation(1), listOf(TimelineItem.parse(raw).copy(files = listOf(FilePatch("file.kt", "+c"))))))
        assertNotEquals(file.version,file.copy(file=FilePatch("file.kt","+a")).version)
        val command = TimelineItem.parse(obj("type" to "commandExecution","command" to "test","exitCode" to 1,
            "durationMs" to 100,"cwd" to "/work","status" to "newStatus"))
        assertTrue(command.text.contains("退出码  1"))
        assertTrue(command.text.contains("100 ms"))
        assertTrue(processRowLabel(command).contains("状态未知"))
    }
}
