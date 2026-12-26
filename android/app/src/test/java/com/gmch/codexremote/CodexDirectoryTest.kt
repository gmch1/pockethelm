package com.gmch.codexremote

import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexDirectoryTest {
    private fun row(id: Int) = SessionInfo("$id", "task $id", "/work/$id", "", "idle", id.toLong())

    @Test fun preservesTheProjectAndKeepsSortingSeparateFromPriority() {
        assertEquals("/work/31", creationDirectory("/work/31", "/work"))
        assertEquals("/work", creationDirectory("", "/work"))
        val old = row(1).workspace().copy(priority = 3)
        val recent = row(2).workspace()
        val data = listOf(old, recent)
        assertEquals(recent, selectSessions(data, "", "", false, true).first())
        assertEquals(old, selectSessions(data, "", "", false, false).first())
        assertEquals(old, selectSessions(data, "", "", false, true, prioritize = true).first())
        val waiting = row(1).copy(runtime = "active", activeFlags = setOf("waitingOnUserInput")).workspace()
        assertTrue(waiting.running)
        assertFalse(row(1).copy(runtime = "active").workspace(cached = true).running)
    }

    @Test fun thirdPageAnchorSurvivesHeadInsertAndDeduplicatesPages() = runBlocking {
        val old = DirectoryWindow((90 downTo 1).map(::row), "old-cursor", 3)
        val calls = mutableListOf<String?>()
        val fresh = readDirectoryWindow(old, false) { cursor ->
            calls.add(cursor)
            val start = cursor?.toInt() ?: 91
            val end = maxOf(1, start - 29)
            (start downTo end).map(::row) to if (end == 1) null else (end - 1).toString()
        }
        assertEquals(listOf(null, "61", "31", "1"), calls)
        assertEquals((91 downTo 1).map(::row), fresh.sessions)
        assertNull(fresh.cursor)
        val appended = readDirectoryWindow(old, true) { cursor ->
            assertEquals("old-cursor", cursor)
            listOf(row(1), row(0)) to null
        }
        assertEquals(91, appended.sessions.size)
        assertTrue(runCatching { readDirectoryWindow(old, true) { emptyList<SessionInfo>() to it } }.isFailure)
    }

    private fun searchClient(block: (String, JSONObject) -> JSONObject): CodexEngineClient {
        val rpc = object : RpcEndpoint {
            override suspend fun writeNotification(method: String, params: JSONObject) = Unit
            override suspend fun call(method: String, params: JSONObject, timeout: Long,
                onResult: (suspend (JSONObject) -> Unit)?, onDispatched: ((String) -> Unit)?) = block(method, params)
        }
        return CodexEngineClient(EngineOrigin("env", "codex", "one"), rpc, "/work")
    }

    @Test fun remoteTitleAndContentQueriesNeverShareCursors() = runBlocking {
        fun thread(id: String) = obj("id" to id, "name" to "任务 $id", "cwd" to "/p")
        val methods = mutableListOf<String>()
        val client = searchClient { method, params ->
            assertEquals("needle", params.string("searchTerm"))
            methods.add(method)
            when (method) {
                "thread/list" -> obj("data" to JSONArray().put(thread("1")))
                "thread/search" -> if (params.string("cursor").isEmpty())
                    obj("data" to JSONArray().put(obj("thread" to thread("1"), "snippet" to "needle"))
                        .put(obj("thread" to thread("2"), "snippet" to "needle")), "nextCursor" to "body2")
                else {
                    assertEquals("body2", params.string("cursor"))
                    obj("data" to JSONArray().put(obj("thread" to thread("3"))))
                }
                else -> error(method)
            }
        }
        val page = client.search("needle", null)
        assertEquals(listOf("1", "2"), page.matches.map { it.id })
        assertEquals("needle", page.matches.first().preview)
        assertEquals("3", client.search("needle", page.next).matches.single().id)
        assertEquals(listOf("thread/list", "thread/search", "thread/search"), methods)
    }

    @Test fun olderServerExplicitlyReportsTitleOnlyResults() = runBlocking {
        val client = searchClient { method, _ ->
            if (method == "thread/search") throw RpcException(-32601, "method not found")
            obj("data" to JSONArray().put(obj("id" to "only")))
        }
        val page = client.search("test", null)
        assertTrue(page.titleOnly)
        assertEquals("only", page.matches.single().id)
    }

    @Test fun unreadAndBlockedSessionsUseTheSameFiltersInDrawerAndList() {
        val rows = UiState(connected = true, sessions = listOf(row(1).copy(unread = true),
            row(2), row(3).copy(runtime = "active")), blockedQueues = setOf("2")).directory()
        assertEquals(listOf("1"), rows.filter(SessionFilter.Unread::matches).map { it.id })
        assertEquals(listOf("2"), rows.filter(SessionFilter.Waiting::matches).map { it.id })
        assertEquals(listOf("3"), rows.filter(SessionFilter.Running::matches).map { it.id })
        assertEquals(3, rows.filter(SessionFilter.All::matches).size)
    }
}
