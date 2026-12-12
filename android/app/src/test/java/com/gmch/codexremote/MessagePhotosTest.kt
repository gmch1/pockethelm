package com.gmch.codexremote

import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.engines.engineItem
import com.gmch.codexremote.engines.presentationItem
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessagePhotosTest {
    private val id = "abc12345678901234567"
    private val path = ImagePolicy.codexPath(id)

    @Test fun captionAndPhotoSlotsSurviveQueueTimelineAndReadingCache() {
        val blocks = messageInput("写着[图片]的文字", listOf(path, "/elsewhere/private.jpeg"))
            .put(obj("type" to "image", "url" to "data:image/jpeg;base64,PRIVATE"))
        val queued = QueuedMessage.parse(obj("id" to "q", "clientUserMessageId" to "c", "input" to blocks))
        val item = TimelineItem.parse(obj("id" to "s", "clientId" to "c", "type" to "userMessage", "content" to blocks))
        assertEquals(listOf(id, "", ""), item.photos!!.ids)
        assertEquals("写着[图片]的文字", item.photos.caption)
        assertEquals(queued.photos, item.photos)
        assertEquals(item, item.engineItem().presentationItem())
        val raw = ResumeSnapshot("env", items = listOf(item)).json().toString()
        assertFalse(raw.contains("PRIVATE") || raw.contains("private.jpeg") || raw.contains("/tmp/"))
        assertEquals(item, ResumeSnapshot.parse(JSONObject(raw)).items.single())
        val row = buildChatRows(listOf(item), emptyList(), listOf(queued)).single()
        assertEquals(item.photos, row.photos)
        assertEquals("3 张图片 · 写着[图片]的文字", row.summary)
        assertEquals("c", row.clientId)
    }

    @Test fun noPhotoIsInventedFromLiteralTextOrArbitraryPaths() {
        val item = TimelineItem.parse(obj("id" to "s", "type" to "userMessage", "content" to textInput("[图片]")))
        assertNull(item.photos)
        for (p in listOf(path + ".png", path.uppercase(), "/other" + path, path.replace(id, "../data"), path.replace(id, ""))) {
            assertNull(ImagePolicy.idFromPath(p))
        }
        assertEquals(id, ImagePolicy.idFromPath(path))
    }

    @Test fun photoReadChecksOwnershipSizeFileTypeAndReplyLength() = runBlocking {
        var metadata = obj("sizeBytes" to 3L, "isFile" to true, "isSymlink" to false)
        val calls = mutableListOf<String>()
        val endpoint = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?): JSONObject {
                calls += method
                assertEquals(path, params.getString("path"))
                return when (method) {
                    "fs/getMetadata" -> metadata
                    "fs/readFile" -> obj("dataBase64" to "AQID")
                    else -> error(method)
                }
            }
        }
        val client = CodexEngineClient(EngineOrigin("test","codex","one"), endpoint, "/test")
        assertNull(client.readPhoto("../../etc"))
        assertTrue(calls.isEmpty())
        assertArrayEquals(byteArrayOf(1,2,3), client.readPhoto(id))
        metadata.put("sizeBytes", 4)
        assertNull(client.readPhoto(id))
        calls.clear()
        metadata.put("isSymlink", true)
        assertNull(client.readPhoto(id))
        metadata.put("isSymlink", false).put("sizeBytes", ImagePolicy.OUTPUT_MAX_BYTES+1)
        assertNull(client.readPhoto(id))
        metadata.remove("sizeBytes")
        assertNull(client.readPhoto(id))
        assertFalse(calls.contains("fs/readFile"))
    }
}
