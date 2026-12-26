package com.gmch.codexremote

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Codex (RemoteViewModel) send-path instrumentation through the real production wiring:
 * real RpcClient over piped JSONL to a scripted app-server, injected into the private rpc
 * field. Covers: SENDING bubble while thread/resume is still blocked, ack receipt, history
 * reconciliation by clientUserMessageId, ack-accepted + history failure, queue path,
 * explicit server rejection, editing during send, and a real disconnect after dispatch.
 * Prefs are isolated per test and deleted afterwards; nothing touches the user's vault.
 */
@RunWith(AndroidJUnit4::class)
class RemoteSendRealtimeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var app: TestPrefsApp
    private lateinit var vm: RemoteViewModel
    private lateinit var state: MutableStateFlow<UiState>
    private lateinit var bridge: FakeRpcBridge

    private fun freshViewModel() {
        app = TestPrefsApp(UUID.randomUUID().toString())
        app.attach(instrumentation.targetContext)
        instrumentation.runOnMainSync { vm = RemoteViewModel(app) }
        state = RemoteViewModel::class.java.getDeclaredField("mutable").let {
            it.isAccessible = true; it.get(vm) as MutableStateFlow<UiState>
        }
        state.value = UiState(connected = true, foreground = true)
        bridge = FakeRpcBridge(vm)
        bridge.scripted["thread/goal/get"] = { obj() }
        bridge.install()
    }

    private fun seedThread(runtime: String, draft: String) {
        state.value = UiState(connected = true, foreground = true,
            selected = SessionInfo("s1", "集成", "/tmp/remote", "", runtime, 0))
        instrumentation.runOnMainSync { vm.draft(draft) }
    }

    private fun vault() = Vault(app.prefsContext)

    /** localKey reads the live profile identity; reflect it instead of guessing the format. */
    private fun remoteKey(type: String, id: String): String {
        val method = RemoteViewModel::class.java.getDeclaredMethod("localKey", String::class.java, String::class.java)
        method.isAccessible = true
        return method.invoke(vm, type, id) as String
    }

    /** Returns false on timeout so tests can assert the wait instead of hanging. */
    private suspend fun await(timeoutMs: Long = 15_000, test: (UiState) -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!test(vm.state.value)) delay(20)
            true
        } ?: with(vm.state.value) {
            error("Await timeout: selected=${selected?.id} sending=$sending busy=$busy history=$historyLoading " +
                "pending=${uncertain != null} editor=$editorLoading phase=$recoveryPhase " +
                "outgoing=${outgoing.map { it.state }} rows=${items.size} error=$error")
        }

    /** Scripts the idle-thread send flow; returns the reference carrying the clientUserMessageId. */
    private fun scriptQueueSend(
        resumeGate: CountDownLatch? = null, resumeEntered: CountDownLatch? = null,
        turnGate: CountDownLatch? = null, turnEntered: CountDownLatch? = null,
        readGate: CountDownLatch? = null, readError: String? = null
    ): AtomicReference<String> {
        val cmd = AtomicReference("")
        bridge.scripted["thread/resume"] = {
            resumeEntered?.countDown()
            resumeGate?.await(5, TimeUnit.SECONDS)
            obj("thread" to obj("id" to "s1", "cwd" to "/tmp/remote", "status" to obj("type" to "idle")),
                "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
        }
        bridge.scripted["thread/queue/add"] = { req ->
            turnEntered?.countDown()
            turnGate?.await(5, TimeUnit.SECONDS)
            cmd.set(req.optJSONObject("params")?.string("clientUserMessageId").orEmpty())
            obj("queuedSubmissionId" to "first") }
        bridge.scripted["thread/read"] = {
            if (readError != null) throw FakeRpcBridge.FakeRpcError(-32000, readError)
            readGate?.await(5, TimeUnit.SECONDS)
            obj("thread" to obj("id" to "s1", "cwd" to "/tmp/remote", "status" to obj("type" to "idle"), "updatedAt" to 0L)) }
        bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/queue/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/items/list"] = {
            obj("data" to JSONArray().put(obj("item" to obj(
                "id" to "i1", "type" to "userMessage", "status" to "completed", "clientId" to cmd.get(),
                "content" to JSONArray().put(obj("type" to "text", "text" to "任务R"))))), "nextCursor" to "") }
        return cmd
    }

    @After
    fun tearDown() {
        try {
            if (::vm.isInitialized) instrumentation.runOnMainSync {
                vm.background()
                vm.viewModelScope.cancel()
            }
        } finally {
            if (::bridge.isInitialized) bridge.close()
            if (::app.isInitialized)
                instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
        if (::bridge.isInitialized) bridge.assertClean()
    }

    @Test fun manualRefreshReportsListSuccessAndFailureWithoutChangingBusy() = runBlocking {
        freshViewModel()
        bridge.scripted["model/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["account/rateLimits/read"] = { obj() }
        bridge.scripted["thread/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["fs/readDirectory"] = { obj("entries" to JSONArray()) }
        suspend fun refresh() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            vm.refreshSessions()
        }
        assertTrue(refresh())
        assertFalse(state.value.busy)
        bridge.scripted["thread/list"] = { throw FakeRpcBridge.FakeRpcError(-32000, "list failed") }
        assertFalse(refresh())
        assertEquals(RecoveryPhase.Failed, state.value.recoveryPhase)
        assertFalse(state.value.busy)
    }

    @Test fun resumeBlockedStillShowsSendingThenReconciles() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        val resumeGate = CountDownLatch(1); val readGate = CountDownLatch(1)
        try {
            val cmd = scriptQueueSend(resumeGate = resumeGate, readGate = readGate)
            instrumentation.runOnMainSync { vm.send(false) }
            // thread/resume is still blocked at the fake server; the bubble must already exist.
            assertTrue(await { it.sending && it.outgoing.size == 1 && it.outgoing[0].state == OutgoingState.SENDING })
            assertEquals("发送中", outgoingStatusLabel(vm.state.value.outgoing[0]))
            resumeGate.countDown()
            // history read is held back, so the QUEUED receipt stays observable.
            assertTrue(await { it.outgoing.isNotEmpty() && it.outgoing[0].state == OutgoingState.QUEUED })
            assertEquals("已排队", vm.state.value.outgoing[0].receipt)
            readGate.countDown()
            assertTrue(await { !it.busy && it.outgoing.isEmpty() && it.items.any { row -> row.clientId == cmd.get() } })
            assertEquals("任务R", vm.state.value.items.first { it.clientId == cmd.get() }.text)
            assertEquals("", vm.state.value.draft)
            assertNull(vm.state.value.uncertain)
        } finally {
            resumeGate.countDown(); readGate.countDown()
        }
    }

    @Test fun ackAcceptedThenHistoryFailureKeepsAccepted() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        scriptQueueSend(readError = "历史读取失败")
        instrumentation.runOnMainSync { vm.send(false) }
        assertTrue(await { !it.busy && it.outgoing.isNotEmpty() && it.outgoing[0].state == OutgoingState.QUEUED })
        assertEquals("已排队", vm.state.value.outgoing[0].receipt)
        // The detail reader posts the inline error before recovery publishes its terminal state.
        assertTrue(await { it.recoveryPhase == RecoveryPhase.Failed && it.historyError == "历史读取失败" })
        assertNull(vm.state.value.uncertain)
        assertFalse(vm.state.value.sending)
        assertFalse(vm.state.value.error.isNullOrBlank())
    }

    @Test fun composerQueuesSecondMessageWhileTheFirstTurnKeepsRunning() = runBlocking {
        freshViewModel()
        seedThread("idle", "任务R")
        val first = scriptQueueSend()
        val queued = AtomicReference("")
        val stopped = AtomicReference("")
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val queues = java.util.concurrent.atomic.AtomicInteger()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val originalStart = bridge.scripted.getValue("thread/queue/add")
        fun thread() = obj("id" to "s1", "cwd" to "/tmp/remote",
            "status" to obj("type" to if (first.get().isEmpty()) "idle" else "active"))
        bridge.scripted["thread/resume"] = {
            obj("thread" to thread(), "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
        }
        bridge.scripted["thread/read"] = { obj("thread" to thread()) }
        bridge.scripted["thread/turns/list"] = {
            obj("data" to JSONArray().put(obj("id" to "t1", "status" to "inProgress")))
        }
        bridge.scripted["thread/queue/add"] = dispatch@{ req ->
            if (first.get().isEmpty()) {
                starts.incrementAndGet()
                return@dispatch originalStart(req)
            }
            queues.incrementAndGet()
            val params = req.getJSONObject("params")
            assertEquals("任务Q", params.getJSONArray("input").getJSONObject(0).string("text"))
            queued.set(params.string("clientUserMessageId"))
            obj("queuedSubmissionId" to "q1")
        }
        bridge.scripted["thread/queue/list"] = {
            val entries = JSONArray()
            if (queued.get().isNotEmpty()) entries.put(obj("id" to "q1", "clientUserMessageId" to queued.get(),
                "input" to JSONArray().put(obj("type" to "text", "text" to "任务Q"))))
            obj("data" to entries)
        }
        bridge.scripted["turn/interrupt"] = { req ->
            stops.incrementAndGet()
            stopped.set(req.getJSONObject("params").string("turnId"))
            obj()
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
            clickComposerAction("发送消息")
            assertTrue(await { !it.busy && it.selected?.activeTurnId == "t1" && it.draft.isEmpty() })
            assertComposerAction("停止执行", "发送消息")
            val firstClientId = first.get()
            val editor = composerNode("消息输入框") { it.isEditable }
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "任务Q")
            }))
            assertTrue(await { it.draft == "任务Q" })
            assertComposerAction("发送消息", "排队发送")
            clickComposerAction("发送消息")
            assertTrue(await { !it.busy && it.outgoing.isEmpty() && it.queue.isNotEmpty() })

            assertTrue(queued.get().isNotEmpty())
            assertEquals(firstClientId, first.get())
            assertEquals("t1", vm.state.value.selected?.activeTurnId)
            assertEquals("", stopped.get())
            assertEquals(queued.get(), vm.state.value.queue.single().clientId)
            assertEquals("任务Q", vm.state.value.queue.single().text)
            assertNull(vm.state.value.uncertain)
            val rows = buildChatRows(vm.state.value.items, vm.state.value.outgoing, vm.state.value.queue)
            assertEquals(1, rows.count { it.queued != null })
            assertEquals(1, rows.count { it.item?.clientId == firstClientId })
            composerNode("独立队列") { it.text?.toString() == "待发送 1" }
            composerNode("待发正文") { it.text?.toString() == "任务Q" }
            composerNode("队列状态") { it.text?.toString() == "排队中 · 本轮结束后发送" }
            assertComposerAction("停止执行", "发送消息")
            clickComposerAction("停止执行")
            assertTrue(await { stopped.get() == "t1" && !it.busy })
            assertEquals(1, starts.get())
            assertEquals(1, queues.get())
            assertEquals(1, stops.get())
        }
    }

    private fun activeFollowUp() {
        freshViewModel()
        seedThread("active", "请先验证一下")
        state.value = state.value.copy(selected = state.value.selected!!.copy(activeTurnId = "t1"))
        val thread = obj("id" to "s1", "cwd" to "/tmp/remote", "name" to "测试补充消息",
            "status" to obj("type" to "active"))
        bridge.scripted["thread/resume"] = {
            obj("thread" to thread, "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
        }
        bridge.scripted["thread/read"] = { obj("thread" to thread) }
        bridge.scripted["thread/turns/list"] = {
            obj("data" to JSONArray().put(obj("id" to "t1", "status" to "inProgress")))
        }
        bridge.scripted["thread/items/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/queue/list"] = { obj("data" to JSONArray()) }
    }

    @Test fun newlyQueuedMessageStaysVisibleAlongsideOlderItems(): Unit = runBlocking {
        activeFollowUp()
        val older = listOf(QueuedMessage("q1", "c1", "先补上回归测试"),
            QueuedMessage("q2", "c2", "检查深色模式下的显示效果"))
        val queued = AtomicReference<JSONObject>()
        fun native(q: QueuedMessage) = obj("id" to q.id, "clientUserMessageId" to q.clientId,
            "input" to textArray(q.text), "hostRevision" to 1, "hostState" to "waiting")
        state.value = state.value.copy(useHost = true, queue = older.map { it.copy(hostRevision = 1, hostState = "waiting") })
        bridge.scripted["thread/queue/add"] = { request ->
            val params = request.getJSONObject("params")
            val entry = obj("id" to "q3", "input" to params.getJSONArray("input"),
                "clientUserMessageId" to params.getString("clientUserMessageId"), "hostRevision" to 1, "hostState" to "waiting")
            queued.set(entry)
            obj("queuedSubmission" to entry)
        }
        bridge.scripted["thread/queue/list"] = {
            val rows = JSONArray(older.map(::native))
            queued.get()?.let { rows.put(it) }
            obj("data" to rows)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
            clickComposerAction("发送消息")
            await { it.queue.size == 3 && it.draft.isEmpty() && !it.historyLoading && !it.sending }
            composerNode("队列数量") { it.text?.toString() == "待发送 3" }
            composerNode("上一条") { it.text?.toString() == older.last().text }
            val latest = composerNode("新消息") { it.text?.toString() == "请先验证一下" }
            var card = latest
            while (!card.isLongClickable && card.parent != null) card = card.parent
            assertTrue(card.isLongClickable)
            fun shot(name: String) {
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    java.io.File(instrumentation.targetContext.cacheDir, "$name.png").outputStream().use {
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bitmap.recycle() }
            }
            shot("queue-visible")
            assertTrue(card.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
            composerNode("编辑") { it.text?.toString() == "编辑" }
            composerNode("插入") { it.text?.toString() == "插入当前任务" }
            delay(400)
            shot("queue-actions")
            assertEquals(3,state.value.queue.size)
        }
    }

    @Test fun badQueueReceiptDoesNotEraseTheDraft(): Unit = runBlocking {
        activeFollowUp()
        bridge.scripted["thread/queue/add"] = { obj("queuedSubmission" to obj("id" to "q",
            "clientUserMessageId" to "unrelated", "input" to textArray("请先验证一下"))) }
        instrumentation.runOnMainSync { vm.send() }
        await { !it.sending && it.uncertain != null }
        assertEquals("请先验证一下",state.value.draft)
        assertEquals(OutgoingState.UNCERTAIN,state.value.outgoing.single().state)
        assertTrue(state.value.queue.isEmpty())
    }

    @Test fun longPressCanStillSteerWithoutStoppingOrQueueing(): Unit = runBlocking {
        activeFollowUp()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val sent = AtomicReference<JSONObject>()
        bridge.scripted["turn/steer"] = { req ->
            calls.incrementAndGet()
            sent.set(req.getJSONObject("params"))
            obj("turnId" to "t1")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
            assertComposerAction("发送消息", "排队发送")
            composerNode("停止执行") { it.contentDescription?.toString() == "停止执行" && it.isEnabled }
            val pic = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            java.io.File(instrumentation.targetContext.cacheDir, "steer.png").outputStream().use {
                pic.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            pic.recycle()
            var arrow = composerNode("长按发送") { it.contentDescription?.toString() == "发送消息" && it.isEnabled }
            while (!arrow.isLongClickable && arrow.parent != null) arrow = arrow.parent
            assertTrue("发送按钮必须支持长按", arrow.isEnabled && arrow.isLongClickable)
            val bounds = Rect().also(arrow::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) }
                finally { event.recycle() }
                if (action == MotionEvent.ACTION_DOWN) delay(ViewConfiguration.getLongPressTimeout() + 250L)
            }
            composerNode("立即发送") { it.contentDescription?.toString() == "立即发送" }
            assertEquals(0, calls.get())
            clickComposerAction("立即发送")
            assertTrue(await { !it.sending && it.draft.isEmpty() && it.outgoing.singleOrNull()?.receipt == "已插入" })
            assertEquals(1, calls.get())
            val params = sent.get()
            assertEquals("t1", params.getString("expectedTurnId"))
            assertEquals("s1", params.getString("threadId"))
            assertEquals(state.value.outgoing.single().clientId, params.getString("clientUserMessageId"))
            assertEquals("请先验证一下", params.getJSONArray("input").getJSONObject(0).getString("text"))
            assertEquals("t1", state.value.selected?.activeTurnId)
            assertTrue(state.value.queue.isEmpty())
            assertNull(state.value.uncertain)
            composerNode("已插入") { it.text?.toString() == "已插入" }
        }
    }

    @Test fun turnChangeDuringResumeAbortsSteerAndPreservesDraft(): Unit = runBlocking {
        activeFollowUp()
        val resume = bridge.scripted.getValue("thread/resume")
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        bridge.scripted["thread/resume"] = { started.countDown(); gate.await(5, TimeUnit.SECONDS); resume(it) }
        try {
            instrumentation.runOnMainSync { vm.send(true) }
            assertTrue(started.await(4, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                state.value = state.value.copy(selected = state.value.selected!!.copy(activeTurnId = "t2"))
            }
        } finally { gate.countDown() }
        assertTrue(await { !it.sending && it.outgoing.singleOrNull()?.state == OutgoingState.FAILED })
        assertEquals("请先验证一下", state.value.draft)
        assertNull(state.value.uncertain)
    }

    @Test fun steerRejectionKeepsImagesAndDraftWithoutResending(): Unit = runBlocking {
        activeFollowUp()
        val img = ChatAttachment.new(byteArrayOf(1, 2, 3), "test.jpg")
        state.value = state.value.copy(attachments = listOf(img))
        bridge.scripted["fs/writeFile"] = { obj() }
        bridge.scripted["turn/steer"] = { req ->
            val input = req.getJSONObject("params").getJSONArray("input")
            assertEquals(ImagePolicy.codexPath(img.id), input.getJSONObject(1).getString("path"))
            throw FakeRpcBridge.FakeRpcError(-32600, "expected active turn id t1 but found t2")
        }
        instrumentation.runOnMainSync { vm.send(true) }
        assertTrue(await { !it.sending && it.error?.contains("当前回合已变化") == true })
        assertEquals("请先验证一下", state.value.draft)
        assertEquals(img.id, state.value.attachments.single().id)
        assertNull(state.value.uncertain)
        assertEquals(OutgoingState.FAILED, state.value.outgoing.single().state)
    }

    private suspend fun assertComposerAction(shown: String, hidden: String) {
        withTimeout(8_000) {
            while (true) {
                val labels = mutableListOf<String>()
                fun walk(node: AccessibilityNodeInfo?) {
                    if (node == null) return
                    if (node.isVisibleToUser) node.contentDescription?.toString()?.let(labels::add)
                    for (i in 0 until node.childCount) walk(node.getChild(i))
                }
                walk(instrumentation.uiAutomation.rootInActiveWindow)
                if (labels.count { it == shown } == 1 && hidden !in labels) break
                delay(100)
            }
        }
    }

    private suspend fun composerNode(label: String, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && matches(node)) return node
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        var found: AccessibilityNodeInfo? = null
        withTimeoutOrNull(8_000) {
            while (found == null) {
                instrumentation.waitForIdleSync()
                found = find(instrumentation.uiAutomation.rootInActiveWindow)
                if (found == null) delay(100)
            }
        }
        if (found == null) {
            val ui = state.value
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(instrumentation.targetContext.cacheDir, "composer-error.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            org.junit.Assert.fail("找不到可用的控件 $label, busy=${ui.busy}, sending=${ui.sending}, draftSize=${ui.draft.length}, " +
                "active=${ui.selected?.runtime}, pending=${ui.uncertain != null}, connected=${ui.connected}")
        }
        return checkNotNull(found)
    }

    private suspend fun clickComposerAction(label: String) {
        // Recomposition may detach the accessibility node between lookup and action.
        // Retry only an unaccepted action; never click again after ACTION_CLICK succeeds.
        val clicked = withTimeoutOrNull(8_000) {
            while (true) {
                instrumentation.waitForIdleSync()
                var button = composerNode(label) { it.contentDescription?.toString() == label && it.isEnabled }
                while (!button.isClickable && button.parent != null) button = button.parent
                if (button.refresh() && button.isEnabled && button.isClickable &&
                    button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@withTimeoutOrNull true
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        assertTrue("点击 $label", clicked == true)
    }

    @Test fun explicitServerRejectionShowsFailedAndKeepsDraft() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        val resumeGate = CountDownLatch(1)
        try {
            bridge.scripted["thread/resume"] = {
                resumeGate.await(5, TimeUnit.SECONDS)
                obj("thread" to obj("id" to "s1", "cwd" to "/tmp/remote", "status" to obj("type" to "idle")),
                    "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess")) }
            bridge.scripted["thread/queue/add"] = { throw FakeRpcBridge.FakeRpcError(-32000, "服务器拒绝该消息") }
            instrumentation.runOnMainSync { vm.send(false) }
            resumeGate.countDown()
            assertTrue(await { !it.busy && it.outgoing.isNotEmpty() && it.outgoing[0].state == OutgoingState.FAILED })
            assertEquals("发送失败", outgoingStatusLabel(vm.state.value.outgoing[0]))
            assertEquals("任务R", vm.state.value.draft)
            assertNull(vm.state.value.uncertain)
            assertFalse(vm.state.value.sending)
        } finally {
            resumeGate.countDown()
        }
    }

    @Test fun newDraftTypedDuringSendIsPreserved() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        val resumeGate = CountDownLatch(1); val resumeEntered = CountDownLatch(1)
        try {
            scriptQueueSend(resumeGate = resumeGate, resumeEntered = resumeEntered)
            instrumentation.runOnMainSync { vm.send(false) }
            assertTrue("resume handler 未进入", resumeEntered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { vm.draft("改稿R") }
            resumeGate.countDown()
            assertTrue(await { !it.busy && it.outgoing.isEmpty() && it.items.isNotEmpty() })
            assertEquals("改稿R", vm.state.value.draft)
            assertEquals("改稿R", vault().get(remoteKey("draft", "s1")))
        } finally {
            resumeGate.countDown()
        }
    }

    @Test fun migratingLegacyDraftDoesNotLoseIdenticalRetypedTextOnAck() = runBlocking {
        freshViewModel()
        vault().put(remoteKey("draft", "s1"), "任务R")
        state.value = UiState()
        instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "测试", "/tmp/remote", "", "idle", 0)) }
        assertTrue(await { !it.editorLoading && it.draftRevision.isNotBlank() })
        val oldRevision = vm.state.value.draftRevision
        val sent = CountDownLatch(1)
        val ack = CountDownLatch(1)
        try {
            scriptQueueSend(turnGate = ack, turnEntered = sent)
            instrumentation.runOnMainSync {
                state.value = state.value.copy(connected = true, foreground = true)
                vm.send()
            }
            assertTrue(sent.await(6, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { vm.draft(""); vm.draft("任务R") }
            assertNotEquals(oldRevision, vm.state.value.draftRevision)
            ack.countDown()
            assertTrue(await { !it.sending && it.uncertain == null && it.items.isNotEmpty() })
            assertEquals("任务R", vm.state.value.draft)
            assertEquals("任务R", vault().get(remoteKey("draft", "s1")))
        } finally { ack.countDown() }
    }

    @Test fun pendingReceiptRestoresUncertainBubbleAfterRestart() = runBlocking {
        freshViewModel()
        vault().put(remoteKey("pending", "s1"), obj("clientId" to "cmd-r", "text" to "恢复R").toString())
        // Explicitly offline: pure restore path, no history RPC, no reader races at teardown.
        state.value = UiState()
        instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "集成", "/tmp/remote", "", "idle", 0)) }
        assertTrue(await { it.outgoing.size == 1 && it.outgoing[0].state == OutgoingState.UNCERTAIN })
        assertEquals("cmd-r", vm.state.value.outgoing[0].clientId)
        assertEquals("恢复R", vm.state.value.outgoing[0].text)
        assertNotNull(vm.state.value.uncertain)
    }

    @Test fun openShowsLatestBeforePrefetchAndDoesNotReadAgainOnRefresh(): Unit = runBlocking {
        freshViewModel()
        scriptQueueSend()
        val gate = CountDownLatch(1)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun question(i: Int) = obj("item" to obj("id" to "u$i", "type" to "userMessage",
            "content" to JSONArray().put(obj("type" to "text", "text" to "问题$i"))))
        bridge.scripted["thread/items/list"] = { request ->
            val params = request.getJSONObject("params")
            val cursor = params.string("cursor")
            val expectedLimit = if (cursor.isEmpty() && calls.isEmpty()) 20 else 100
            assertEquals(expectedLimit, params.getInt("limit"))
            calls.add(cursor)
            val rows = JSONArray()
            val next = when (cursor) {
                "" -> {
                    rows.put(question(12))
                    repeat(19) { rows.put(obj("item" to obj("type" to "reasoning", "id" to "r$it"))) }
                    if (expectedLimit > 20) {
                        (11 downTo 6).forEach { rows.put(question(it)) }
                        (5 downTo 1).forEach { rows.put(question(it)) }
                    }
                    if (expectedLimit > 20) "fourth" else "second"
                }
                "second" -> {
                    gate.await(8, TimeUnit.SECONDS)
                    (11 downTo 6).forEach { rows.put(question(it)) }
                    "third"
                }
                "third" -> {
                    (5 downTo 1).forEach { rows.put(question(it)) }
                    "fourth"
                }
                else -> error("Fetched past the requested window")
            }
            obj("data" to rows, "nextCursor" to next)
        }
        try {
            instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "测试", "/tmp/remote", "", "idle", 0)) }
            await { it.items.lastOrNull()?.id == "u12" && it.olderLoading && !it.historyLoading }
            instrumentation.runOnMainSync { vm.moreHistory(); vm.moreHistory() }
            gate.countDown()
            await { !it.olderLoading && it.historyCursor == "fourth" }
            assertEquals((1..12).map { "u$it" }, state.value.items.filter { it.kind == "userMessage" }.map { it.id })
            instrumentation.runOnMainSync { vm.retryHistory() }
            await { calls.size >= 4 && !it.historyLoading }
            assertEquals(listOf("", "second", "third", ""), calls.toList())
            assertEquals("fourth",state.value.historyCursor)
            assertEquals("u1",state.value.items.first().id)
        } finally { gate.countDown() }
    }

    @Test fun earlierReadFailureRetainsLatestAndIsRetryable(): Unit = runBlocking {
        freshViewModel()
        scriptQueueSend()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        bridge.scripted["thread/items/list"] = { request ->
            val older = request.getJSONObject("params").has("cursor")
            if (older && attempts.incrementAndGet() == 1) throw FakeRpcBridge.FakeRpcError(-32000,"offline")
            val id = if (older) "then" else "now"
            obj("data" to JSONArray().put(obj("item" to obj("id" to id, "type" to "agentMessage", "text" to id))),
                "nextCursor" to if (older) "" else "before")
        }
        instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "测试", "/tmp/remote", "", "idle", 0)) }
        await { it.olderFailed && !it.olderLoading }
        assertNull(state.value.error)
        assertEquals("now",state.value.items.single().id)
        instrumentation.runOnMainSync { vm.moreHistory() }
        await { it.items.size == 2 && !it.olderLoading }
        assertEquals(listOf("then","now"),state.value.items.map { it.id })
        assertFalse(state.value.olderFailed)
        assertNull(state.value.historyCursor)
    }

    @Test fun leavingWhilePrefetchingCannotPrependToTheNextThread(): Unit = runBlocking {
        freshViewModel()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        bridge.scripted["thread/read"] = { request ->
            val id = request.getJSONObject("params").string("threadId")
            obj("thread" to obj("id" to id, "cwd" to "/tmp/remote", "status" to obj("type" to "notLoaded")))
        }
        bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/items/list"] = { request ->
            val params = request.getJSONObject("params")
            val id = params.string("threadId")
            if (params.has("cursor")) {
                entered.countDown()
                gate.await(8, TimeUnit.SECONDS)
            }
            val page = if (params.has("cursor")) "old" else id
            obj("data" to JSONArray().put(obj("item" to obj("id" to page, "type" to "agentMessage", "text" to page))),
                "nextCursor" to if (page == "A") "older" else "")
        }
        fun open(id: String) = instrumentation.runOnMainSync {
            vm.openThread(SessionInfo(id, id, "/tmp/remote", "", "notLoaded", 0))
        }
        try {
            open("A")
            assertTrue(entered.await(8,TimeUnit.SECONDS))
            open("B")
        } finally { gate.countDown() }
        await { it.selected?.id == "B" && !it.historyLoading && it.items.any { row -> row.id == "B" } }
        assertEquals(listOf("B"),state.value.items.map { it.id })
        assertFalse(state.value.olderLoading)
        assertFalse(state.value.olderFailed)
        assertNull(state.value.historyCursor)
    }

    @Test fun paginatedHistoryReconcilesOldBubble() = runBlocking {
        freshViewModel()
        @Suppress("UNCHECKED_CAST")
        val map = RemoteViewModel::class.java.getDeclaredField("outgoingBySession")
            .apply { isAccessible = true }.get(vm) as MutableMap<OutgoingKey, MutableList<OutgoingMessage>>
        val record = OutgoingMessage("s1", "old-cmd", "更早的任务", OutgoingState.ACCEPTED)
        map[OutgoingKey(vm.state.value.profile.identity, "s1")] = mutableListOf(record)
        state.value = UiState(connected = true, foreground = true,
            selected = SessionInfo("s1", "集成", "/tmp/remote", "", "idle", 0),
            historyCursor = "c1", outgoing = listOf(record))
        bridge.scripted["thread/items/list"] = {
            obj("data" to JSONArray().put(obj("item" to obj("id" to "i0", "type" to "userMessage",
                "status" to "completed", "clientId" to "old-cmd",
                "content" to JSONArray().put(obj("type" to "text", "text" to "更早的任务"))))), "nextCursor" to "") }
        instrumentation.runOnMainSync { vm.moreHistory() }
        assertTrue(await { !it.busy && it.items.any { row -> row.clientId == "old-cmd" } && it.outgoing.isEmpty() })
        assertTrue(map[OutgoingKey(vm.state.value.profile.identity, "s1")].isNullOrEmpty())
        // Offline reopen of the same thread: the removed record cannot come back at the bottom.
        state.value = state.value.copy(connected = false)
        instrumentation.runOnMainSync { vm.back() }
        instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "集成", "/tmp/remote", "", "idle", 0)) }
        assertTrue(vm.state.value.outgoing.isEmpty())
        assertTrue(buildChatRows(vm.state.value.items, vm.state.value.outgoing, vm.state.value.queue)
            .none { it.outgoing != null })
    }

    @Test fun eventFirstThenDisconnectReleasesProtection() = runBlocking {
        freshViewModel(); seedThread("idle", "任务H")
        val turnGate = CountDownLatch(1); val turnEntered = CountDownLatch(1)
        try {
            scriptQueueSend(turnGate = turnGate, turnEntered = turnEntered)
            instrumentation.runOnMainSync { vm.send(false) }
            assertTrue(await { it.outgoing.size == 1 && it.outgoing[0].state == OutgoingState.SENDING })
            // Wait for the real dispatch: pending persisted, request at the server.
            assertTrue("thread/queue/add 未进入", turnEntered.await(5, TimeUnit.SECONDS))
            val cmd = vm.state.value.outgoing[0].clientId
            assertNotNull(vm.state.value.uncertain)
            // The formal userMessage arrives first; the ack is still blocked at the server.
            val event = obj("method" to "item/started", "params" to obj("threadId" to "s1",
                "item" to obj("id" to "i1", "type" to "userMessage", "status" to "completed",
                    "clientId" to cmd, "content" to JSONArray().put(obj("type" to "text", "text" to "任务H")))))
            instrumentation.runOnMainSync {
                val method = RemoteViewModel::class.java.getDeclaredMethod("handle", JSONObject::class.java)
                method.isAccessible = true
                method.invoke(vm, event)
            }
            // Formal evidence published by paint must release the pending protection.
            assertTrue(await { it.uncertain == null && it.items.any { row -> row.clientId == cmd } && it.outgoing.isEmpty() })
            assertNull(vault().get(remoteKey("pending", "s1")))
            instrumentation.runOnMainSync { vm.draft("新草稿H") }
            instrumentation.runOnMainSync { vm.disconnect("断线") }
            assertTrue(await { !it.connected })
            // No duplicate 待确认 bubble, no resurrection, the new draft survives.
            assertTrue(vm.state.value.outgoing.isEmpty())
            assertNull(vm.state.value.uncertain)
            assertTrue(vm.state.value.items.any { row -> row.clientId == cmd })
            assertEquals("新草稿H", vm.state.value.draft)
        } finally {
            turnGate.countDown()
        }
    }

    @Test fun reopeningThreadKeepsInFlightSending() = runBlocking {
        freshViewModel(); seedThread("idle", "任务S")
        val turnGate = CountDownLatch(1); val turnEntered = CountDownLatch(1)
        try {
            val cmd = scriptQueueSend(turnGate = turnGate, turnEntered = turnEntered)
            instrumentation.runOnMainSync { vm.send(false) }
            assertTrue(await { it.outgoing.size == 1 && it.outgoing[0].state == OutgoingState.SENDING })
            // Only after the real dispatch does the round trip prove record preservation.
            assertTrue("thread/queue/add 未进入", turnEntered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { vm.openThread(SessionInfo("s2", "其他", "/tmp/remote", "", "idle", 0)) }
            instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "集成", "/tmp/remote", "", "idle", 0)) }
            // The in-flight record survives the round trip: 发送中 restored, and the
            // settled-protection banner must NOT appear for an unsettled send.
            assertTrue(await { it.selected?.id == "s1" && it.outgoing.size == 1 &&
                it.outgoing[0].state == OutgoingState.SENDING })
            assertTrue(vm.state.value.sending)
            assertFalse(pendingProtectionVisible(vm.state.value.uncertain != null, vm.state.value.sending))
            turnGate.countDown()
            assertTrue(await { !it.busy && !it.sending && it.outgoing.isEmpty() &&
                it.items.any { row -> row.clientId == cmd.get() } })
        } finally {
            turnGate.countDown()
        }
    }

    @Test fun disconnectAfterDispatchMarksUncertainWithProtection() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        val turnGate = CountDownLatch(1); val turnEntered = CountDownLatch(1)
        try {
            scriptQueueSend(turnGate = turnGate, turnEntered = turnEntered)
            instrumentation.runOnMainSync { vm.send(false) }
            assertTrue("thread/queue/add 未进入", turnEntered.await(5, TimeUnit.SECONDS))
            // Real connection loss after dispatch (not an RPC error): the write may have
            // landed, so the receipt must be 结果待确认 with the persisted protection kept.
            instrumentation.runOnMainSync { vm.disconnect("测试断线") }
            turnGate.countDown()
            assertTrue(await { !it.connected && it.outgoing.isNotEmpty() && it.outgoing[0].state == OutgoingState.UNCERTAIN })
            assertEquals("结果待确认", outgoingStatusLabel(vm.state.value.outgoing[0]))
            assertNotNull(vm.state.value.uncertain)
            assertEquals("任务R", vm.state.value.draft)
        } finally {
            turnGate.countDown()
        }
    }

    @Test fun formalEventReplacesBubbleWithoutFlicker() = runBlocking {
        freshViewModel(); seedThread("idle", "任务R")
        val turnGate = CountDownLatch(1)
        try {
            scriptQueueSend(turnGate = turnGate)
            instrumentation.runOnMainSync { vm.send(false) }
            assertTrue(await { it.outgoing.size == 1 && it.outgoing[0].state == OutgoingState.SENDING })
            val cmd = vm.state.value.outgoing[0].clientId
            // Drive the REAL handle() with an item/started for this message on the main thread.
            val event = obj("method" to "item/started", "params" to obj("threadId" to "s1",
                "item" to obj("id" to "i1", "type" to "userMessage", "status" to "inProgress",
                    "clientId" to cmd, "content" to JSONArray().put(obj("type" to "text", "text" to "任务R")))))
            instrumentation.runOnMainSync {
                val method = RemoteViewModel::class.java.getDeclaredMethod("handle", JSONObject::class.java)
                method.isAccessible = true
                method.invoke(vm, event)
                // Same frame: reconcile must not have run before paint published the items —
                // exactly one row (the bubble) must be visible, never an empty gap.
                val rows = buildChatRows(vm.state.value.items, vm.state.value.outgoing, vm.state.value.queue)
                assertEquals(1, rows.size)
                assertNotNull(rows[0].outgoing)
            }
            // After the throttled publish (and its reconciliation): still exactly one row,
            // now the formal message — buildChatRows hides the overlap before the record goes.
            assertTrue(await {
                val rows = buildChatRows(vm.state.value.items, vm.state.value.outgoing, vm.state.value.queue)
                rows.size == 1 && rows[0].item?.id == "i1"
            })
            turnGate.countDown()
            assertTrue(await { !it.busy && it.outgoing.isEmpty() && vm.state.value.items.any { row -> row.id == "i1" } })
            // The bubble must not resurrect beside the formal message after the ack lands.
            assertEquals(1, buildChatRows(vm.state.value.items, vm.state.value.outgoing, vm.state.value.queue).size)
        } finally {
            turnGate.countDown()
        }
    }

    @Test fun openingPaintsHistoryBeforeControlProbeFinishes(): Unit = runBlocking {
        freshViewModel()
        scriptQueueSend()
        val gate = CountDownLatch(1)
        bridge.scripted["thread/turns/list"] = {
            gate.await(5, TimeUnit.SECONDS)
            obj("data" to JSONArray())
        }
        val start = android.os.SystemClock.elapsedRealtime()
        instrumentation.runOnMainSync { vm.openThread(SessionInfo("s1", "测试", "/tmp/remote", "", "idle", 0)) }
        try {
            await(3500) { it.items.isNotEmpty() && !it.editorLoading }
            val visible = android.os.SystemClock.elapsedRealtime() - start
            instrumentation.runOnMainSync { vm.draft("timing") }
            assertNotNull(state.value.deliveryBlock())
            delay(250)
            gate.countDown()
            await { it.deliveryBlock() == null }
            val ready = android.os.SystemClock.elapsedRealtime() - start
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("syncTiming", "visibleMs=$visible sendReadyMs=$ready")
            })
        } finally { gate.countDown() }
    }

    @Test fun hostQueueVisibleWithoutAttachingDormantThread(): Unit = runBlocking {
        freshViewModel()
        bridge.scripted["session.follow"] = { obj("watching" to "s1") }
        bridge.scripted["thread/read"] = {
            obj("thread" to obj("id" to "s1","status" to obj("type" to "notLoaded")))
        }
        bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/items/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/queue/list"] = {
            obj("data" to JSONArray().put(obj("id" to "a", "clientUserMessageId" to "b",
                "input" to textArray("paused"), "hostRevision" to 2, "hostState" to "paused")))
        }
        instrumentation.runOnMainSync {
            state.value = state.value.copy(useHost = true, blockedQueues = setOf("s1"))
            vm.openPending("s1")
        }
        await { !it.historyLoading && it.queue.blocker()?.hostState == "paused" }
        assertEquals("notLoaded", state.value.selected?.runtime)
    }

    @Test fun reconnectPreservesPickerButRequiresNewControlSnapshot(): Unit = runBlocking {
        freshViewModel()
        seedThread("idle","keep")
        val owner = vm.draftOwner()
        val old = vm.attachmentScope()
        instrumentation.runOnMainSync { vm.disconnect() }
        bridge.close()
        bridge.assertClean()
        assertEquals(owner, vm.draftOwner())
        assertNotEquals(old, vm.attachmentScope())
        bridge = FakeRpcBridge(vm)
        bridge.install()
        scriptQueueSend(readError = "not ready")
        instrumentation.runOnMainSync {
            state.value = state.value.copy(connected = true)
            vm.retryHistory()
        }
        await { it.historyError != null && !it.historyLoading }
        assertNotNull(state.value.deliveryBlock())
        scriptQueueSend()
        instrumentation.runOnMainSync { vm.retryHistory() }
        await { it.deliveryBlock() == null }
        assertEquals(owner,vm.draftOwner())
        instrumentation.runOnMainSync { vm.back() }
        assertNotEquals(owner,vm.draftOwner())
    }

    @Test fun inlineSteerIsOneTapAndDoesNotChangeDefault(): Unit = runBlocking {
        activeFollowUp()
        val received = AtomicReference<JSONObject>()
        bridge.scripted["turn/steer"] = {
            received.set(it.getJSONObject("params"))
            obj("turnId" to "t1")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
            var button = composerNode("插话") { it.text?.toString() == "插话" }
            while (!button.isClickable && button.parent != null) button = button.parent
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await { !it.sending && it.draft.isEmpty() }
            assertEquals("t1",received.get().string("expectedTurnId"))
            assertTrue(state.value.preferQueue)
        }
    }

    @Test fun stopThenSendWaitsForExactTurnBeforeStarting(): Unit = runBlocking {
        activeFollowUp()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val idle = obj("id" to "s1", "status" to obj("type" to "idle"))
        bridge.scripted["turn/interrupt"] = {
            assertEquals("t1",it.getJSONObject("params").string("turnId"))
            calls.add("stop")
            obj()
        }
        bridge.scripted["thread/turns/list"] = {
            obj("data" to JSONArray().put(obj("id" to "t1","status" to "interrupted")))
        }
        bridge.scripted["thread/resume"] = {
            obj("thread" to idle, "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
        }
        bridge.scripted["thread/read"] = { obj("thread" to idle) }
        bridge.scripted["turn/start"] = {
            calls.add("start")
            obj("turn" to obj("id" to "t2", "status" to "inProgress"))
        }
        instrumentation.runOnMainSync { vm.send(stopFirst = true) }
        await { it.stopping && it.replacing && calls.isNotEmpty() }
        assertEquals(listOf("stop"),calls.toList())
        assertNotNull(state.value.deliveryBlock())
        await { !it.sending && !it.replacing && it.draft.isEmpty() }
        assertEquals(listOf("stop","start"),calls.toList())
    }

    @Test fun editingDuringStopCancelsAutomaticSubmission(): Unit = runBlocking {
        activeFollowUp()
        bridge.scripted["turn/interrupt"] = { obj() }
        instrumentation.runOnMainSync { vm.send(stopFirst = true) }
        await { it.stopping && it.replacing }
        instrumentation.runOnMainSync { vm.draft("new draft") }
        await { !it.replacing && it.error != null }
        assertEquals("new draft",state.value.draft)
        assertTrue(state.value.outgoing.isEmpty())
    }

    @Test fun stopAndSendDoesNotInterruptWithAWaitingQueue(): Unit = runBlocking {
        activeFollowUp()
        bridge.scripted["thread/queue/list"] = {
            obj("data" to JSONArray().put(obj("id" to "q","clientUserMessageId" to "c","input" to textArray("older"))))
        }
        instrumentation.runOnMainSync { vm.send(stopFirst = true) }
        await { it.error != null && !it.replacing }
        assertEquals("请先验证一下",state.value.draft)
        assertFalse(state.value.stopping)
    }
}
