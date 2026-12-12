package com.gmch.codexremote

import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyImageTest {
    private val paths = ReplyImagePaths("/home/test/projects", "/home/test/projects/demo")
    private val screenshot = "/home/test/.local/state/pockethelm/latest-tables/grid-table-stream.png"
    private fun photos(text: String) = parseMarkdown(text, paths).filter { it.kind == "photos" }
        .flatMap { block -> block.runs.mapNotNull { it.photo } }

    @Test fun oldScreenshotLinksAndInlineImagesRenderWithoutRawPaths() {
        val source = "[查看表格](file://$screenshot) · ![发送效果](artifacts/preview%20v2.png)"
        assertEquals(listOf(screenshot, "/home/test/projects/demo/artifacts/preview v2.png"), photos(source))
        val label = parseMarkdown(source, paths).first().runs.joinToString("") { it.text }
        assertEquals("查看表格 · 发送效果", label)
        assertEquals(listOf(screenshot), photos("截图：$screenshot"))
        assertEquals(listOf(screenshot), photos("`$screenshot`"))
        assertEquals(listOf("/mnt/data/one.png"), photos("![图](sandbox:/mnt/data/one.png)"))
        assertEquals(listOf(screenshot), photos("![]($screenshot) ![]($screenshot)"))
    }

    @Test fun blocksOutsidePathsAndCodeFencesStayTextOnly() {
        for (url in listOf("file://other/home/test/projects/demo/one.png", "https://images.example/a.png",
            "/home/test/projects/other/pic.png", "/home/else/.local/state/pockethelm/demo/a.jpg",
            "~/.local/state/pockethelm/connect/pair.png", "/etc/pic.jpg", "file:///etc/test.png", "../pic.png", "%2e%2e/not-here.jpg",
            "artifacts/%2e%2e/not-here.jpg", "artifacts/a.png?redirect=x.png", ".private/pic.jpeg",
            "data:image/png;base64,x", "artifacts/not-image.txt", "file://$screenshot#more.jpg")) {
            assertNull(url, paths.resolve(url))
        }
        assertTrue(photos("```\n$screenshot\n```").isEmpty())
        assertTrue(photos("![外部图片](https://example.org/file.jpg)").isEmpty())
        assertTrue(parseMarkdown("![截图]($screenshot)").none { it.kind == "photos" })
        assertEquals(8, photos((1..12).joinToString(" ") { "![](artifacts/$it.png)" }).size)
    }

    @Test fun readOnlyUsesBoundedRegularFilesUnderRealDirectories() = runBlocking {
        var symlink: String? = null
        var reads = 0
        val rpc = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                val path = params.getString("path")
                return when (method) {
                    "fs/getMetadata" -> obj("isFile" to (path == screenshot), "isDirectory" to (path != screenshot),
                        "isSymlink" to (path == symlink), "sizeBytes" to 3)
                    "fs/readFile" -> { reads++; assertEquals(screenshot, path); obj("dataBase64" to "AQID") }
                    else -> error(method)
                }
            }
        }
        val reader = CodexEngineClient(EngineOrigin("test", "codex", "server"), rpc, "/home/test/projects")
        assertArrayEquals(byteArrayOf(1, 2, 3), reader.readReplyImage(paths, screenshot))
        symlink = "/home/test/.local/state/pockethelm/latest-tables"
        assertNull(reader.readReplyImage(paths, screenshot))
        symlink = screenshot
        assertNull(reader.readReplyImage(paths, screenshot))
        assertNull(reader.readReplyImage(paths, "/other/image.png"))
        assertEquals(1, reads)
    }
}
