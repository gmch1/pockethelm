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
        codexBridge.scripted["thread/goal/get"] = { obj() }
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
                    TimelineItem("patch", "fileChange", "preview", turnId = "u1", originalLength = 20,
                        files = listOf(FilePatch("demo", "+comp", true, versionOverride =
                            ReviewFile("u1","patch",FilePatch("demo","+complete-end-marker")).version)))))
                activity.setContent { PocketHelmTheme { RemoteApp(codex) } }
            }
            codexDispatch(obj("id" to 18, "method" to "item/fileChange/requestApproval",
                "params" to obj("threadId" to "s1", "turnId" to "u1", "itemId" to "patch")))
            reviewAwait { reviewNodes().any { it.text?.contains("文件改动审批") == true } }
            var banner = reviewNodes().first { it.text?.contains("文件改动审批") == true }
            while (!banner.isClickable && banner.parent != null) banner = banner.parent
            assertTrue(banner.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            // Both the inline card and the sheet expose the same decisions. Wait
            // for the sheet window before interacting with its accessibility nodes.
            reviewAwait {
                val nodes = reviewNodes()
                nodes.none { it.text?.contains("文件改动审批") == true } &&
                    nodes.any { it.text?.toString() == "读取完整改动" }
            }
            instrumentation.waitForIdleSync()
            fun enabled(label: String): Boolean {
                var node = reviewNodes().first { it.text?.toString() == label }
                while (!node.isClickable && node.isEnabled && node.parent != null) node = node.parent
                return node.isEnabled
            }
            reviewAwait { reviewNodes().any { it.text?.toString() == "允许" } }
            assertFalse(enabled("允许"))
            assertTrue(enabled("拒绝"))
            reviewClick("读取完整改动")
            reviewAwait { reviewNodes().any { it.text?.contains("complete-end-marker") == true } }
            assertTrue(enabled("允许"))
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
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewAwait {
                val nodes = reviewNodes()
                nodes.none { it.text?.contains("命令审批") == true } &&
                    nodes.any { it.text?.toString() == "允许" }
            }
            instrumentation.waitForIdleSync()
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

    @Test fun alertTargetsAreDistinctAndBoundToTheActiveProfile() {
        freshCodex()
        codexBridge.scripted["thread/read"] = {
            assertEquals("s2", it.getJSONObject("params").getString("threadId"))
            obj("thread" to obj("id" to "s2", "name" to "target", "status" to obj("type" to "notLoaded")))
        }
        codexBridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        codexBridge.scripted["thread/items/list"] = { obj("data" to JSONArray()) }
        val profile = codexState.value.profile.identity
        val a = TaskAlerts.intent(codexApp,profile,"s1",true)
        val b = TaskAlerts.intent(codexApp,profile,"s2",true)
        assertFalse(a.filterEquals(b))
        assertFalse(a.filterEquals(TaskAlerts.intent(codexApp,profile,"s1",false)))
        assertNull(TaskAlerts.target(codexApp, android.content.Intent(a).putExtra("token","wrong")))
        val target = checkNotNull(TaskAlerts.target(codexApp,b))
        instrumentation.runOnMainSync {
            codexState.value = codexState.value.copy(saved = true, connected = false)
            codex.openAlert(target.copy(profile = "other"))
            assertEquals("s1",codexState.value.selected?.id)
            codexState.value = codexState.value.copy(connected = true)
            codex.openAlert(target)
            assertEquals("s2",codexState.value.selected?.id)
        }
        reviewAwait { !codexState.value.historyLoading && codexState.value.selected?.title == "target" }
    }

    @Test fun editorAndQueueKeepDraftAcrossAConflict() {
        freshCodex()
        val a = QueuedMessage("q", "c", "original", hostRevision = 1, hostState = "paused")
        val later = (2..3).map { QueuedMessage("q$it", "c$it", "later$it", hostRevision = 1, hostState = "waiting") }
        codexState.value = codexState.value.copy(useHost = true, queue = listOf(a) + later, draft = "long draft")
        codexBridge.scripted["session.follow"] = { request ->
            assertEquals("s1", request.getJSONObject("params").getString("threadId"))
            obj("watching" to "s1")
        }
        codexBridge.scripted["thread/queue/list"] = { obj("data" to JSONArray()) }
        // Disappeared rows trigger the normal, read-only history reconciliation.
        codexBridge.scripted["thread/read"] = {
            obj("thread" to obj("id" to "s1", "name" to "集成", "status" to obj("type" to "notLoaded")))
        }
        codexBridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        codexBridge.scripted["thread/items/list"] = { obj("data" to JSONArray()) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.contentDescription?.toString() == "全屏编辑" } }
            var expand = reviewNodes().first { it.contentDescription?.toString() == "全屏编辑" }
            while (!expand.isClickable && expand.parent != null) expand = expand.parent
            assertTrue(expand.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewClick("完成")
            assertEquals("long draft", codexState.value.draft)
            reviewClick("有消息已暂停，后续消息需等待")
            reviewClick("编辑")
            reviewAwait { reviewNodes().any { it.isEditable && it.text?.toString() == "original" } }
            val field = reviewNodes().first { it.isEditable && it.text?.toString() == "original" }
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"my edit")
            }))
            reviewAwait {
                val nodes = reviewNodes()
                val text = nodes.firstOrNull { it.text?.toString() == "保存" }
                nodes.any { it.isEditable && it.text?.toString() == "my edit" } &&
                    text != null && text.isEnabled && (text.isClickable || text.parent?.isEnabled == true)
            }
            reviewClick("保存")
            reviewAwait { codexState.value.queue.isEmpty() && reviewNodes().any { it.text?.toString() == "my edit" } }
            reviewClick("取消")
        }
    }

    @Test fun referencesAndCommandsOnlyModifyTheCurrentDraft() {
        freshCodex()
        codexState.value = codexState.value.copy(profile = ConnectionProfile(root = "/tmp"),
            draft = "查看 @", selected = codexState.value.selected!!.copy(runtime = "idle"))
        codexBridge.scripted["fs/getMetadata"] = { obj("isDirectory" to true, "isSymlink" to false) }
        codexBridge.scripted["fs/readDirectory"] = {
            assertEquals("/tmp/remote", it.getJSONObject("params").getString("path"))
            obj("entries" to JSONArray().put(obj("fileName" to "README.md", "isFile" to true)))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.contentDescription?.toString() == "引用项目文件" } }
            var button = reviewNodes().first { it.contentDescription?.toString() == "引用项目文件" }
            while (!button.isClickable && button.parent != null) button = button.parent
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewClick("README.md")
            reviewAwait { codexState.value.draft == "查看 @README.md" }
            instrumentation.runOnMainSync { codex.draft("/工") }
            reviewClick("/工具")
            reviewAwait { reviewNodes().any { it.text?.toString() == "会话工具" } }
            assertFalse(reviewNodes().any { it.text?.toString() == "语音输入" })
            assertTrue(codexState.value.draft.isEmpty())
            assertTrue(codexBridge.clientWrites.isEmpty())
        }
    }

    @Test fun dockOffersBothActionsAndShowsLiveProgressWithoutSubmitting() {
        freshCodex()
        codexState.value = codexState.value.copy(
            selected = codexState.value.selected!!.copy(activeTurnId = "turn"),
            draft = "keep", items = listOf(TimelineItem("op","commandExecution","echo demo", "inProgress", turnId = "turn")))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.text?.toString() == "插话" } }
            assertTrue(codexState.value.preferQueue)
            assertTrue(reviewNodes().any { it.contentDescription?.toString() == "停止执行" })
            assertEquals("keep", codexState.value.draft)
            assertFalse(codexState.value.sending)
            reviewClick("0/1 项")
            reviewAwait { reviewNodes().any { it.text?.toString() == "任务进度" } }
            codexState.value = codexState.value.copy(items = listOf(
                TimelineItem("op","commandExecution","echo demo", "completed", turnId = "turn")))
            reviewAwait { reviewNodes().any { it.text?.toString()?.contains("已运行") == true } }
            assertTrue(codexBridge.clientWrites.isEmpty())
        }
    }

    @Test fun attachmentPanelGroupsPhotosFilesAndProjectReferences() {
        freshCodex()
        codexState.value = codexState.value.copy(documentUpload = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.contentDescription?.toString() == "附件与快捷命令" } }
            assertFalse(reviewNodes().any { it.contentDescription?.toString() == "语音输入" })
            assertTrue(reviewNodes().any { it.contentDescription?.toString() == "新建对话" })
            var button = reviewNodes().first { it.contentDescription?.toString() == "附件与快捷命令" }
            while (!button.isClickable && button.parent != null) button = button.parent
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewAwait {
                val labels = reviewNodes().map { it.text?.toString() }
                labels.containsAll(listOf("添加图片", "引用项目文件", "上传手机文件并引用", "查看文件改动"))
            }
        }
    }

    @Test fun cachedApprovalCannotBeSentBeforeSynchronization() = runBlocking {
        freshCodex()
        val patch = TimelineItem("patch","fileChange","demo +old",turnId = "u1",
            files = listOf(FilePatch("demo","+old")))
        codexState.value = codexState.value.copy(historyCached = true, items = listOf(patch))
        codexDispatch(obj("id" to 18, "method" to "item/fileChange/requestApproval",
            "params" to obj("threadId" to "s1", "turnId" to "u1", "itemId" to "patch")))
        val request = codexState.value.approvals.single()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            codex.decide(request,"accept",patch).join()
            assertTrue(codexBridge.clientWrites.isEmpty())
            val fresh = patch.copy(text = "demo +new",files = listOf(FilePatch("demo","+new")))
            codexState.value = codexState.value.copy(historyCached = false, items = listOf(fresh))
            codex.decide(request,"accept",patch).join()
            assertTrue(codexBridge.clientWrites.isEmpty())
            codex.decide(request,"accept",fresh).join()
        }
        reviewAwait { codexBridge.clientWrites.size == 1 }
        assertEquals("accept",codexBridge.clientWrites.single().getJSONObject("result").getString("decision"))
    }

    @Test fun queueBackupAccessibleWithoutLiveRows() {
        freshCodex()
        val backup = obj("clientId" to "legacy","text" to "saved copy","fromQueue" to true)
        val session = checkNotNull(codexState.value.selected)
        val storageKey = "pending:${codexState.value.profile.identity}:${session.id}:recovered"
        Vault(codexApp).put(storageKey, backup.toString())
        instrumentation.runOnMainSync {
            codexState.value = codexState.value.copy(connected = false)
            codex.openThread(session)
        }
        reviewAwait { codexState.value.recoveredQueue != null }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewClick("查看副本")
            reviewAwait { reviewNodes().any { it.text?.toString() == "saved copy" } }
            assertTrue(reviewNodes().any { it.contentDescription?.toString() == "复制原文" })
            reviewClick("删除副本")
            reviewClick("确认")
            reviewAwait { codexState.value.recoveredQueue == null }
            assertNull(Vault(codexApp).get(storageKey))
            instrumentation.runOnMainSync { codex.back(); codex.openThread(session) }
            reviewAwait { !codexState.value.editorLoading }
            assertNull(codexState.value.recoveredQueue)
            assertTrue(codexBridge.clientWrites.isEmpty())
        }
    }

    @Test fun confirmedHistoryKeepsUnknownQueueAction() {
        freshCodex()
        val row = QueuedMessage("q", "cid", "already sent", hostRevision = 2, hostState = "unknown")
        codexState.value = codexState.value.copy(useHost = true, queue = listOf(row),
            items = listOf(TimelineItem("m","userMessage","already sent",clientId = "cid")))
        val dismissals = java.util.concurrent.atomic.AtomicInteger()
        codexBridge.scripted["queue.dismiss"] = {
            assertEquals("q",it.getJSONObject("params").getString("queuedSubmissionId"))
            dismissals.incrementAndGet()
            obj()
        }
        codexBridge.scripted["thread/read"] = {
            obj("thread" to obj("id" to "s1","status" to obj("type" to "notLoaded")))
        }
        for (method in listOf("thread/queue/list","thread/items/list","thread/turns/list"))
            codexBridge.scripted[method] = { obj("data" to JSONArray()) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewClick("聊天记录中已有此消息")
            reviewClick("我已检查")
            reviewClick("移除记录")
            reviewAwait { codexState.value.queue.isEmpty() && !codexState.value.busy }
            assertEquals(1,dismissals.get())
        }
    }

    @Test fun sceneQuickDraftAndDrawerDoNotSubmit() {
        freshCodex()
        val selected = codexState.value.selected!!.copy(runtime = "idle", title = "阅读当前项目")
        val other = selected.copy(id = "s2", title = "检查更新", cwd = "/work/remote", unread = true)
        codexState.value = codexState.value.copy(selected = selected, sessions = listOf(selected, other))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.text?.toString() == "看看工作区" } }
            reviewScreenshot("scene-empty")
            reviewClick("看看工作区")
            reviewAwait { codexState.value.draft.startsWith("阅读当前项目") }
            var button = reviewNodes().first { it.contentDescription?.toString() == "会话列表" }
            while (!button.isClickable && button.parent != null) button = button.parent
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewAwait { reviewNodes().any { it.text?.toString() == "全部会话与项目" } }
            reviewClick("未读 1")
            reviewAwait { reviewNodes().any { it.text?.toString() == "检查更新" } }
            reviewClick("全部")
            var folders = reviewNodes().first { it.contentDescription?.toString() == "按项目分组" }
            while (!folders.isClickable && folders.parent != null) folders = folders.parent
            assertTrue(folders.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewAwait { reviewNodes().any { it.text?.toString() == "/tmp/remote" } }
            reviewScreenshot("scene-drawer")
            reviewClick("/work/remote")
            reviewAwait { reviewNodes().none { it.text?.toString() == "检查更新" } }
            reviewClick("/work/remote")
            reviewAwait { reviewNodes().any { it.text?.toString() == "检查更新" } }
            assertTrue(codexState.value.draft.startsWith("阅读当前项目"))
            assertTrue(codexBridge.clientWrites.isEmpty())
        }
    }

    @Test fun sceneLongPressQuotesAnswerAndApprovesInline() {
        freshCodex()
        codexState.value = codexState.value.copy(selected = codexState.value.selected!!.copy(title = "修复表单重复提交"),
            items = listOf(
                TimelineItem("u","userMessage","登录按钮连点会重复提交，帮我看看是哪里的问题。"),
                TimelineItem("r","reasoning","先检查登录按钮的状态更新时机。"),
                TimelineItem("c","commandExecution","$ git status","completed"),
                TimelineItem("a","agentMessage","**找到原因了。** 请求完成前按钮仍然可以点击。\n\n```kotlin\nif (submitting) return\nsubmitting = true\n```\n现在运行测试来确认修复。")))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(codex) } } }
            reviewAwait { reviewNodes().any { it.text?.contains("现在运行测试") == true } }
            var response = reviewNodes().first { it.text?.contains("现在运行测试") == true }
            while (!response.isLongClickable && response.parent != null) response = response.parent
            assertTrue(response.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
            reviewClick("引用")
            reviewAwait { codexState.value.draft.startsWith("> **找到原因") }
            reviewAwait { reviewNodes().any { it.contentDescription?.toString() == "移除引用" } }
            var remove = reviewNodes().first { it.contentDescription?.toString() == "移除引用" }
            while (!remove.isClickable && remove.parent != null) remove = remove.parent
            assertTrue(remove.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            reviewAwait { codexState.value.draft.isEmpty() }
            scenario.onActivity { it.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(it.window.decorView.windowToken, 0) }
            codexDispatch(obj("id" to 8, "method" to "item/commandExecution/requestApproval",
                "params" to obj("threadId" to "s1", "turnId" to "u1", "itemId" to "c2",
                    "command" to "./gradlew test", "cwd" to "/workspace/demo")))
            reviewAwait { reviewNodes().any { it.text?.toString() == "允许" } }
            reviewScreenshot("scene-inline")
            reviewClick("允许")
            reviewAwait { codexBridge.clientWrites.size == 1 }
        }
    }
}
