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

    @Test fun toolObservationsCannotMasqueradeAsUndeliverableReplies() {
        fun view(id: String, value: String) = TimelineItem.parse(obj("id" to id, "type" to "imageView", "path" to value))
        val rows = buildChatRows(listOf(view("a", "/tmp/helm-ui.sample/board.png"),
            view("b", "/home/test/projects/other/pic.jpg"), view("c", "artifacts/table.png"),
            TimelineItem.parse(obj("type" to "imageGeneration", "id" to "d", "savedPath" to "/tmp/output.png"))), emptyList())
        assertEquals(listOf("processRow", "processRow", "image", "image"), rows.map { chatRowRenderKind(it, paths) })
        assertEquals(listOf("a","b"), processGroups(rows, paths).getValue("a").map { it.key })
        assertEquals(listOf("a","b","c"), processGroups(rows).getValue("a").map { it.key })
        assertNull(paths.nativeImage("/tmp/helm-ui.sample/board.png"))
        assertNull(paths.nativeImage("../other/pic.jpg"))
        assertNull(paths.nativeImage("https://example.org/a.png"))
        assertNull(paths.nativeImage("~/.local/state/pockethelm/connect/screenshots/qr.png"))
    }

    @Test fun nativeFilenamesAndMarkdownUseSeparateEscaping() {
        val expected = "/home/test/projects/demo/artifacts/预览 #1 50%?.png"
        assertEquals(expected,paths.nativeImage(expected))
        assertEquals(expected,paths.nativeImage("./artifacts/预览 #1 50%?.png"))
        assertEquals(expected,paths.resolve("artifacts/预览%20%231%2050%25%3F.png"))
        assertEquals("/home/test/projects/demo/artifacts/%41.png", paths.nativeImage("artifacts/%41.png"))
        assertEquals("/home/test/projects/demo/artifacts/A.png", paths.resolve("artifacts/%41.png"))
        assertEquals(listOf("/home/test/projects/demo/docs/design/pockethelm-server/preview.png"),
            photos("![原型](docs/design/pockethelm-server/preview.png)"))
        val failed = TimelineItem.parse(obj("type" to "imageGeneration", "failure" to "error", "savedPath" to "old.png"))
        assertEquals("",failed.entityId)
    }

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

    @Test fun exportedBytesMustMatchTheLinkBeforeCaching() = runBlocking {
        val rpc = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                val image = params.getString("path").endsWith(".png")
                return when (method) {
                    "fs/getMetadata" -> obj("isFile" to image, "isDirectory" to !image, "isSymlink" to false, "sizeBytes" to 3)
                    "fs/readFile" -> obj("dataBase64" to "YWJj")
                    else -> error(method)
                }
            }
        }
        val client = CodexEngineClient(EngineOrigin("test", "codex", "test"), rpc, "/home/test/projects")
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val path = paths.resolve("~/.local/state/pockethelm/screenshots/$digest.png")!!
        assertEquals(digest, paths.exportDigest(path))
        assertArrayEquals("abc".toByteArray(), client.readReplyImage(paths,path))
        assertNull(client.readReplyImage(paths, path.replace(digest, "0".repeat(64))))
        assertNull(paths.exportDigest("/home/test/projects/demo/$digest.png"))
        val missing = parseMarkdown("![图](/tmp/session/pic.png)",paths).flatMap { it.runs }
        assertTrue(missing.any { "尚未导出" in it.text })
        assertFalse(missing.any { "/tmp" in it.text || it.photo != null })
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

    @Test fun documentLinksSupportLineAnchorsCommonTypesAndRootSlash() {
        assertEquals(
            "/home/test/projects/demo/src/Main.kt",
            paths.document("file:///home/test/projects/demo/src/Main.kt#L10-L25")
        )
        assertEquals(
            "/home/test/projects/demo/.github/workflows/ci.yml",
            paths.document(".github/workflows/ci.yml")
        )
        assertEquals(
            "/home/test/projects/demo/Makefile",
            paths.document("Makefile")
        )
        assertEquals(
            "/home/test/projects/demo/report 50% [1].json",
            paths.document("report 50% [1].json")
        )
        assertNull(paths.document(".private/secret.json"))
        val deep = (1..20).joinToString("/") { "d$it" } + "/out.tar.gz"
        assertEquals("/home/test/projects/demo/$deep", paths.document(deep))
        val rootSlash = ReplyImagePaths("/", "/workspace/app")
        assertEquals("/workspace/app/config.toml", rootSlash.document("config.toml"))
        // Dot-directory cwd under root="/" must still be blocked.
        val rootDotCwd = ReplyImagePaths("/", "/home/user/.config")
        assertNull(rootDotCwd.document("config.toml"))
        // Task-exported screenshot must resolve its specific root for chunkedFileRead.
        val taskShot = "/home/test/.local/state/pockethelm/my-task/screenshots/shot.png"
        assertEquals("/home/test/.local/state/pockethelm/my-task/screenshots", paths.rootOf(taskShot, true))
        // Mixed plain image + file:/// document in a single paragraph must emit both.
        val mixed = parseMarkdown("图：$screenshot 文档：file:///home/test/projects/demo/Makefile", paths)
        assertTrue(mixed.any { it.kind == "photos" && it.runs.any { r -> r.photo == screenshot } })
        assertTrue(mixed.any { it.kind == "files" && it.runs.any { r -> r.file == "/home/test/projects/demo/Makefile" } })

        // Inline code file reference keeps visible label in prose AND emits a FileCard block.
        val blocks = parseMarkdown("请查看 `docs/report.json` 文件", paths)
        val prose = blocks.first { it.kind == "text" }.runs.joinToString("") { it.text }
        assertTrue("inline code filename must stay visible: $prose", prose.contains("docs/report.json"))
        val files = blocks.filter { it.kind == "files" }.flatMap { it.runs.mapNotNull { r -> r.file } }
        assertEquals(listOf("/home/test/projects/demo/docs/report.json"), files)
    }

    @Test fun fileInfoAllowsOsAncestorSymlinksAndChunkedDownloadStreamsToFile() = runBlocking {
        val checkedDirs = mutableListOf<String>()
        var chunkModified = 200L
        val rpc = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                return when (method) {
                    "fs/getMetadata" -> {
                        val p = params.getString("path")
                        checkedDirs += p
                        // Simulate /home being an OS symlink: must NOT be queried or fail!
                        assertNotEquals("/home", p)
                        assertNotEquals("/home/test", p)
                        val isFile = p.endsWith("out.json")
                        obj("isFile" to isFile, "isDirectory" to !isFile, "isSymlink" to false, "sizeBytes" to 5L, "modifiedAtMs" to 100L)
                    }
                    "host/fileInfo" -> obj("isFile" to true, "isSymlink" to false, "sizeBytes" to 6L, "modifiedAtMs" to 200L)
                    "host/readFileChunk" -> {
                        val offset = params.getLong("offset")
                        if (offset == 0L) obj("dataBase64" to "YWJj", "bytesRead" to 3, "sizeBytes" to 6L, "modifiedAtMs" to 200L, "eof" to false)
                        else obj("dataBase64" to "ZGVm", "bytesRead" to 3, "sizeBytes" to 6L, "modifiedAtMs" to chunkModified, "eof" to true)
                    }
                    else -> error(method)
                }
            }
        }
        val direct = CodexEngineClient(EngineOrigin("test", "codex", "s"), rpc, "/home/test/projects", chunkedFileRead = false)
        val info = direct.fileInfo(paths, "/home/test/projects/demo/sub/out.json", false)
        assertEquals(5L, info.size)
        assertTrue("/home/test/projects/demo" in checkedDirs)

        val chunked = CodexEngineClient(EngineOrigin("test", "codex", "s"), rpc, "/home/test/projects", chunkedFileRead = true)
        val hostInfo = chunked.fileInfo(paths, "/home/test/projects/demo/out.json", false)
        val tmp = java.io.File.createTempFile("chunk-test", ".tmp")
        try {
            chunked.downloadToFile(paths, hostInfo, tmp, RemoteFile.MAX_FILE, false)
            assertEquals("abcdef", tmp.readText())
            // Mid-transfer modification must fail cleanly instead of stitching mismatched chunks.
            chunkModified = 999L
            assertTrue(runCatching { chunked.downloadToFile(paths, hostInfo, tmp, RemoteFile.MAX_FILE, false) }.isFailure)
        } finally {
            tmp.delete()
        }
    }
}
