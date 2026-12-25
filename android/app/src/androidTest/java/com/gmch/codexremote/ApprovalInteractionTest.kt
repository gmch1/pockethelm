package com.gmch.codexremote

import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Interaction answering through the real production wiring (task 2026-11-02-interaction-approvals):
 * real RpcClient over piped JSONL injected into the private rpc field.
 *
 * Codex: approval requests reach handle(), decisions echo the typed request id, sent-state
 * waits for resolution, stale/double decides never write, resolved/turn-end/disconnect withdraw.
 */
@RunWith(AndroidJUnit4::class)
class ApprovalInteractionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    // ---------------- Codex approvals ----------------

    private lateinit var codexApp: TestPrefsApp
    private lateinit var codex: RemoteViewModel
    private lateinit var codexState: MutableStateFlow<UiState>
    private lateinit var codexBridge: FakeRpcBridge

    private fun freshCodex() {
        codexApp = TestPrefsApp(UUID.randomUUID().toString())
        codexApp.attach(instrumentation.targetContext)
        instrumentation.runOnMainSync { codex = RemoteViewModel(codexApp) }
        codexState = RemoteViewModel::class.java.getDeclaredField("mutable").let {
            it.isAccessible = true; it.get(codex) as MutableStateFlow<UiState>
        }
        codexState.value = UiState(connected = true, foreground = true,
            selected = SessionInfo("s1", "集成", "/tmp/remote", "", "active", 0))
        codexBridge = FakeRpcBridge(codex)
        codexBridge.install()
    }

    /** Feeds a server message into the production event path (same entry as the RpcClient onEvent). */
    private fun codexDispatch(message: JSONObject) {
        val handle = RemoteViewModel::class.java.getDeclaredMethod("handle", JSONObject::class.java)
        handle.isAccessible = true
        instrumentation.runOnMainSync { handle.invoke(codex, message) }
    }

    private fun commandApproval(id: Any, vararg decisions: Any): JSONObject = obj(
        "id" to id, "method" to "item/commandExecution/requestApproval",
        "params" to obj("threadId" to "s1", "turnId" to "u1", "itemId" to "c1", "kind" to "command",
            "command" to "rm -rf build", "cwd" to "/tmp/remote",
            "availableDecisions" to JSONArray().apply { decisions.forEach { put(it) } }))

    private suspend fun awaitCodex(timeoutMs: Long = 15_000, test: (UiState) -> Boolean): Boolean =
        withTimeout(timeoutMs) { while (!test(codex.state.value)) delay(20); true }

    @Test fun approvalDecisionEchoesTypedIdThenResolves() = runBlocking {
        freshCodex()
        codexDispatch(commandApproval(7, "accept", "acceptForSession", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        val approval = codex.state.value.approvals.single()
        assertEquals("n:7", approval.key)
        assertEquals(listOf("accept", "acceptForSession", "decline"), approval.decisions)
        assertEquals("command", approval.kind)

        instrumentation.runOnMainSync { codex.decide(approval, "accept") }
        withTimeout(10_000) { while (codexBridge.clientWrites.isEmpty()) delay(20) }
        val write = codexBridge.clientWrites.single()
        // The numeric id must stay numeric — never coerced to a string.
        assertEquals(7, write.getInt("id"))
        assertEquals("accept", write.getJSONObject("result").string("decision"))
        assertTrue(awaitCodex { it.approvals.singleOrNull()?.sent == true })

        // Another client answered first: the card withdraws and never comes back.
        codexDispatch(obj("method" to "serverRequest/resolved",
            "params" to obj("threadId" to "s1", "requestId" to 7)))
        assertTrue(awaitCodex { it.approvals.isEmpty() })
        delay(100)
        assertTrue(codex.state.value.approvals.isEmpty())
    }

    @Test fun stringRequestIdNeverClearsNumericApproval() = runBlocking {
        freshCodex()
        codexDispatch(commandApproval(7, "accept", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        codexDispatch(obj("method" to "serverRequest/resolved",
            "params" to obj("threadId" to "s1", "requestId" to "7")))
        delay(200)
        assertEquals(1, codex.state.value.approvals.size)
        codexDispatch(obj("method" to "serverRequest/resolved",
            "params" to obj("threadId" to "s1", "requestId" to 7)))
        assertTrue(awaitCodex { it.approvals.isEmpty() })
    }

    @Test fun decideAfterResolutionWritesNothingAndDoubleDecideIsBlocked() = runBlocking {
        freshCodex()
        codexDispatch(commandApproval("s-9", "accept", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        val approval = codex.state.value.approvals.single()
        codexDispatch(obj("method" to "serverRequest/resolved",
            "params" to obj("threadId" to "s1", "requestId" to "s-9")))
        assertTrue(awaitCodex { it.approvals.isEmpty() })
        // Stale tap: the request is gone, nothing may be written for it.
        instrumentation.runOnMainSync { codex.decide(approval, "accept") }
        delay(300)
        assertTrue(codexBridge.clientWrites.isEmpty())

        // Live approval with a STRING id: the second tap is blocked by the sent state, one write.
        codexDispatch(commandApproval("3", "accept", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        val live = codex.state.value.approvals.single()
        instrumentation.runOnMainSync { codex.decide(live, "decline") }
        withTimeout(10_000) { while (codexBridge.clientWrites.isEmpty()) delay(20) }
        instrumentation.runOnMainSync { codex.decide(live, "decline") }
        delay(300)
        assertEquals(1, codexBridge.clientWrites.size)
        assertEquals("decline", codexBridge.clientWrites.single().getJSONObject("result").string("decision"))
        // The string id "3" is echoed verbatim as a string — never coerced to a number.
        assertEquals("3", codexBridge.clientWrites.single().getString("id"))
    }

    @Test fun turnCompletionWithdrawsItsApprovalsAndDisconnectClearsAll() = runBlocking {
        freshCodex()
        codexDispatch(commandApproval(5, "accept", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        codexDispatch(obj("method" to "turn/completed",
            "params" to obj("threadId" to "s1", "turn" to obj("id" to "u1", "status" to "completed"))))
        assertTrue(awaitCodex { it.approvals.isEmpty() })

        codexDispatch(commandApproval(6, "accept", "decline"))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        instrumentation.runOnMainSync { codex.disconnect() }
        assertTrue(awaitCodex { it.approvals.isEmpty() })
    }

    @Test fun objectOnlyDecisionsRenderUnsupportedAndDecideRefuses() = runBlocking {
        freshCodex()
        codexDispatch(commandApproval(8, JSONObject().put("acceptWithExecpolicyAmendment", JSONObject())))
        assertTrue(awaitCodex { it.approvals.size == 1 })
        val approval = codex.state.value.approvals.single()
        assertTrue(approval.hasObjectDecisions)
        assertTrue("交集为空时不得渲染决策按钮", approval.decisions.isEmpty())
        instrumentation.runOnMainSync { codex.decide(approval, "accept") }
        delay(300)
        assertTrue("未支持的决策不得写入", codexBridge.clientWrites.isEmpty())
        assertNotNull(codex.state.value.error)
    }

    private fun reviewNodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) { if (n == null) return; result.add(n); for (i in 0 until n.childCount) walk(n.getChild(i)) }
        walk(instrumentation.uiAutomation.rootInActiveWindow)
        return result.filter { it.isVisibleToUser }
    }
    private fun reviewAwait(test: () -> Boolean) { val end = System.currentTimeMillis() + 10000; while(!test() && System.currentTimeMillis() < end) Thread.sleep(100); assertTrue(test()) }
    private fun reviewClick(text: String) {
        reviewAwait { reviewNodes().any { it.text?.toString() == text } }
        var n = reviewNodes().first { it.text?.toString() == text }
        while (!n.isClickable && n.parent != null) n = n.parent
        assertTrue(n.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
    private fun reviewScreenshot(name: String) {
        instrumentation.waitForIdleSync(); Thread.sleep(700)
        val folder = java.io.File(instrumentation.targetContext.cacheDir, "interaction-review").apply { mkdirs() }
        var captured = instrumentation.uiAutomation.takeScreenshot()
        repeat(4) { if (captured == null) { Thread.sleep(250); captured = instrumentation.uiAutomation.takeScreenshot() } }
        val bitmap = checkNotNull(captured) { "UI screenshot unavailable after keyboard dismissal" }
        try { java.io.File(folder, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } } finally { bitmap.recycle() }
    }
    @Test fun compactApprovalCanReadOriginalPatch() {
        freshCodex()
        codexBridge.scripted["thread/items/read"] = { request ->
            assertEquals("u1", request.getJSONObject("params").string("turnId"))
            val patch = obj("type" to "fileChange", "id" to "patch",
                "changes" to JSONArray().put(obj("path" to "demo", "diff" to "+complete-end-marker")))
            obj("data" to JSONArray().put(obj("turnId" to "u1", "item" to patch)))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                codexState.value = codexState.value.copy(items = listOf(
                    TimelineItem("patch", "fileChange", "preview", turnId = "u1", originalLength = 20)))
                activity.setContent { PocketHelmTheme { RemoteApp(codex) } }
            }
            codexDispatch(obj("id" to 18, "method" to "item/fileChange/requestApproval",
                "params" to obj("threadId" to "s1", "turnId" to "u1", "itemId" to "patch")))
            reviewAwait { reviewNodes().any { it.text?.contains("文件改动审批") == true } }
            var banner = reviewNodes().first { it.text?.contains("文件改动审批") == true }
            while (!banner.isClickable && banner.parent != null) banner = banner.parent
            assertTrue(banner.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewClick("读取完整改动")
            reviewAwait { reviewNodes().any { it.text?.contains("complete-end-marker") == true } }
            assertTrue(codexBridge.clientWrites.isEmpty())
        }
    }

    @Test fun reviewCodexApprovalSheetUi() = runBlocking {
        freshCodex()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                codexState.value = codexState.value.copy(saved = false, foreground = true)
                activity.setContent { PocketHelmTheme { RemoteApp(codex) } }
            }
            codexDispatch(commandApproval(7, "accept", "decline"))
            reviewAwait { reviewNodes().any { it.text?.toString()?.contains("命令审批") == true } }
            var node = reviewNodes().first { it.text?.toString()?.contains("命令审批") == true }
            while (!node.isClickable && node.parent != null) node = node.parent
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            reviewAwait { reviewNodes().any { it.text?.toString() == "允许" } }
            reviewScreenshot("codex-approval")
            reviewClick("允许")
            reviewAwait { codexBridge.clientWrites.isNotEmpty() }
            reviewScreenshot("codex-approval-sent")
            assertEquals("accept", codexBridge.clientWrites.single().getJSONObject("result").getString("decision"))
        }
    }

    @After
    fun tearDown() {
        try {
            if (::codex.isInitialized) instrumentation.runOnMainSync {
                codex.background(); codex.viewModelScope.cancel()
            }
        } finally {
            if (::codexBridge.isInitialized) codexBridge.close()
            val apps = mutableListOf<TestPrefsApp>()
            if (::codexApp.isInitialized) apps += codexApp
            apps.forEach {
                instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${it.namespace}-vault")
            }
        }
        if (::codexBridge.isInitialized) codexBridge.assertClean()
    }
}
