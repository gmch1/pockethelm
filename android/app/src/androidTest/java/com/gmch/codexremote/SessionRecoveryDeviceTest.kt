package com.gmch.codexremote

import androidx.lifecycle.viewModelScope
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import com.gmch.codexremote.data.ConversationCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The server keeps accepting requests while A's response is withheld. This tests
 * request ownership, not a real engine's ability to execute RPCs concurrently. */
@RunWith(AndroidJUnit4::class)
class SessionRecoveryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private class Bridge(val vm: Any, val afterSubmit: Boolean = false) : Closeable {
        var started = false
        val interruptedTurn = AtomicReference<String>()
        val enteredA = CountDownLatch(1)
        val interrupts = java.util.concurrent.atomic.AtomicInteger()
        private val held = AtomicReference<JSONObject?>()
        private val input = PipedInputStream()
        private val output = PipedOutputStream(input)
        private val serverInput = PipedInputStream()
        private val clientOutput = PipedOutputStream(serverInput)
        val rpc = RpcClient(input, clientOutput, { event ->
            withContext(Dispatchers.Main) {
                vm.javaClass.getDeclaredMethod("handle", JSONObject::class.java).apply { isAccessible = true }.invoke(vm, event)
            }
        }, {})
        private fun result(request: JSONObject): JSONObject {
            val p = request.getJSONObject("params")
            val id = p.string("threadId")
            return when (request.string("method")) {
                "turn/interrupt" -> { interruptedTurn.set(p.string("turnId")); interrupts.incrementAndGet(); obj() }
                "thread/queue/add" -> {
                    started = true
                    val event = obj("method" to "turn/started", "params" to obj("threadId" to id,
                        "turn" to obj("id" to "turn-A", "status" to "inProgress")))
                    output.write((event.toString() + "\n").toByteArray())
                    obj("queuedSubmissionId" to "queue-A")
                }
                "thread/resume" -> obj("thread" to obj("id" to id, "status" to obj("type" to "idle")),
                    "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
                "thread/read" -> obj("thread" to obj("id" to id, "name" to "会话$id", "cwd" to "/tmp/recovery",
                    "status" to obj("type" to "notLoaded")))
                else -> obj("data" to JSONArray())
            }
        }
        private fun respond(r: JSONObject) = synchronized(output) {
            output.write((obj("id" to r.get("id"), "result" to result(r)).toString() + "\n").toByteArray())
            output.flush()
        }
        private val worker = thread(name = "recovery-test-server") {
            try {
                serverInput.bufferedReader().useLines { lines -> lines.forEach { line ->
                    val r = JSONObject(line)
                    val p = r.getJSONObject("params")
                    if (r.string("method") == "thread/read" && p.string("threadId") == "A" && (!afterSubmit || started)) {
                        held.set(r); enteredA.countDown()
                    } else respond(r)
                } }
            } catch (_: IOException) { }
        }
        init { vm.javaClass.getDeclaredField("rpc").apply { isAccessible = true }.set(vm, rpc) }
        fun releaseA() { held.getAndSet(null)?.let(::respond) }
        override fun close() {
            rpc.close(); clientOutput.close(); output.close(); input.close(); serverInput.close()
            worker.join(2_000); check(!worker.isAlive)
        }
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> state(vm: Any) = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    @Test fun openFromListSendThenStopWhilePostAckHistoryIsBlocked(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        val flow = state<UiState>(vm)
        val row = SessionInfo("A", "离线相册的首屏优化", "/tmp/gallery", "检查图片解码耗时", "idle", 1)
        flow.value = UiState(connected = true, foreground = true, sessions = listOf(row))
        suspend fun node(label: String): AccessibilityNodeInfo = withTimeout(8_000) {
            fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (n == null) return null
                if (n.isVisibleToUser && n.isEnabled &&
                    (if (label == "消息输入框") n.isEditable
                     else n.contentDescription?.toString() == label || n.text?.toString() == label)) return n
                for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
                return null
            }
            var element = find(instrumentation.uiAutomation.rootInActiveWindow)
            while (element == null) { delay(60); element = find(instrumentation.uiAutomation.rootInActiveWindow) }
            element
        }
        suspend fun click(label: String) {
            withTimeout(8000) {
                while (true) {
                    instrumentation.waitForIdleSync()
                    var target = node(label)
                    while (!target.isClickable && target.parent != null) target = target.parent
                    if (target.refresh() && target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) break
                    delay(80)
                }
            }
        }
        suspend fun type(text: String) {
            withTimeout(8000) {
                while (true) {
                    instrumentation.waitForIdleSync()
                    val input = node("消息输入框")
                    if (input.refresh() && input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    })) break
                    delay(80)
                }
                while (flow.value.draft != text) delay(20)
            }
        }
        try {
            Bridge(vm, afterSubmit = true).use { server ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
                    click(row.title)
                    withTimeout(5000) { while (flow.value.selected == null || flow.value.historyLoading) delay(10) }
                    type("检查图片解码")
                    click("发送消息")
                    assertTrue(server.enteredA.await(6, TimeUnit.SECONDS))
                    assertFalse(flow.value.busy)
                    assertEquals("turn-A", flow.value.selected?.activeTurnId)
                    type("保留这条补充要求")
                    node("发送消息")
                    instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                        File(instrumentation.targetContext.cacheDir, "v2-controlled.png").outputStream().use {
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        bitmap.recycle()
                    }
                    click("更多")
                    click("停止执行")
                    withTimeout(3000) { while (server.interrupts.get() < 1) delay(10) }
                    withContext(Dispatchers.Main) { vm.interrupt().join() }
                    server.rpc.call("fence", obj(), timeout = 2000)
                    assertEquals(1, server.interrupts.get())
                    assertEquals("turn-A", server.interruptedTurn.get())
                    assertEquals("保留这条补充要求", flow.value.draft)
                    assertTrue(flow.value.stopping)
                    server.releaseA()
                }
            }
        } finally {
            withContext(Dispatchers.Main) { vm.disconnect(); vm.viewModelScope.cancel() }
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun unchangedWindowRefreshesRetentionAndRecreatesEvictedRow() = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        val cache = ConversationCache(app, Vault(app))
        val other = ConversationCache(app, Vault(app))
        fun snapshot(id: Int) = ResumeSnapshot("env", selected = SessionInfo(id.toString(), "title", "/tmp", "", "idle", 1),
            items = listOf(TimelineItem("msg", "agentMessage", "test")))
        val now = System.currentTimeMillis()
        try {
            for (i in 0..31) cache.save(snapshot(i), now + i)
            cache.save(snapshot(0), now + 32)
            cache.save(snapshot(32), now + 33)
            assertNotNull(cache.read("env", "0"))
            assertNull(cache.read("env", "1"))
            for (i in 33..64) other.save(snapshot(i), now + i + 1)
            assertNull(cache.read("env", "0"))
            cache.save(snapshot(0), now + 66)
            assertNotNull(cache.read("env", "0"))
        } finally {
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun encryptedWindowsAreIndependentAndDoNotRestoreAnActiveTurn(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        val cache = ConversationCache(app, Vault(app))
        try {
            val row = SessionInfo("A", "private-title", "/private", "", "active", 1, activeTurnId = "old-turn")
            val old = ResumeSnapshot("env", selected = row, items = listOf(TimelineItem("id","agentMessage","private-answer")))
            val now = System.currentTimeMillis()
            cache.save(old, now)
            cache.save(old.copy(items = listOf(TimelineItem("id","agentMessage","stale"))), now - 1)
            assertNull(cache.read("other", "A"))
            assertNull(cache.read("env", "B"))
            val restored = cache.read("env", "A")!!
            assertEquals("private-answer", restored.items.single().text)
            assertEquals("", restored.selected!!.activeTurnId)
            assertTrue(app.noBackupFilesDir.listFiles().orEmpty().any { it.name == "codex-windows.db" })
            app.noBackupFilesDir.listFiles().orEmpty().forEach {
                assertFalse(String(it.readBytes(), Charsets.ISO_8859_1).contains("private-answer"))
            }
        } finally {
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun codexSwitchesWhileOldResponseIsMissingAndIgnoresItWhenItArrives() = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var vm: RemoteViewModel
        instrumentation.runOnMainSync { vm = RemoteViewModel(app) }
        val flow = state<UiState>(vm)
        flow.value = UiState(connected = true)
        try {
            Bridge(vm).use { server ->
                fun open(id: String) = instrumentation.runOnMainSync {
                    vm.openThread(SessionInfo(id, id, "/tmp/recovery", "", "idle", 0))
                }
                open("A")
                assertTrue(server.enteredA.await(5, TimeUnit.SECONDS))
                lateinit var interrupt: Job
                instrumentation.runOnMainSync {
                    flow.value = flow.value.copy(selected = flow.value.selected!!.copy(runtime = "active", activeTurnId = "turn-A"))
                    interrupt = vm.interrupt()
                }
                withTimeout(2_000) { interrupt.join() }
                assertEquals("history read must not hold the control-action lock", 1, server.interrupts.get())
                open("B")
                withTimeout(5_000) { while (flow.value.recoveryPhase != RecoveryPhase.Ready) delay(10) }
                assertEquals("B", flow.value.selected?.id)
                assertFalse(flow.value.busy)
                server.releaseA()
                server.rpc.call("fence", obj(), timeout = 2_000)
                assertEquals("B", flow.value.selected?.id)
                assertNull(flow.value.historyError)
            }
        } finally {
            instrumentation.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.prefsContext.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun explicitDisconnectDoesNotReconnectOnForeground(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var c: RemoteViewModel
        lateinit var d: DshViewModel
        instrumentation.runOnMainSync {
            c = RemoteViewModel(app); d = DshViewModel(app)
            state<UiState>(c).value = UiState(saved = true, connected = true)
            state<DshState>(d).value = DshState(connected = true)
            DshViewModel::class.java.getDeclaredField("active").apply { isAccessible = true }.set(d, true)
            c.disconnectManually(); d.disconnectManually()
            c.foreground(); d.foreground()
            assertFalse(c.state.value.connected); assertFalse(d.state.value.connected)
            assertNull(RemoteViewModel::class.java.getDeclaredField("connectionJob").apply { isAccessible = true }.get(c))
            assertNull(DshViewModel::class.java.getDeclaredField("job").apply { isAccessible = true }.get(d))
            c.viewModelScope.cancel(); d.viewModelScope.cancel()
        }
        instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        app.prefsContext.noBackupFilesDir.deleteRecursively()
    }

    @Test fun detailTimeoutFinishesWithoutErrorOnNextSuccessfulRecovery(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var vm: RemoteViewModel
        instrumentation.runOnMainSync { vm = RemoteViewModel(app); vm.recovery.detailBudgetMs = 120 }
        val state = state<UiState>(vm); state.value = UiState(connected = true)
        Bridge(vm).use {
            try {
                instrumentation.runOnMainSync { vm.openThread(SessionInfo("A", "A", "/tmp/recovery", "", "idle", 0)) }
                withTimeout(5_000) { while (state.value.recoveryPhase != RecoveryPhase.Failed) delay(10) }
                assertFalse(state.value.historyLoading)
                assertFalse(state.value.busy)
                instrumentation.runOnMainSync { vm.openThread(SessionInfo("B", "B", "/tmp/recovery", "", "idle", 0)) }
                withTimeout(5_000) { while (state.value.recoveryPhase != RecoveryPhase.Ready) delay(10) }
                assertNull(state.value.historyError); assertNull(state.value.error)
            } finally { instrumentation.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() } }
        }
        instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        app.prefsContext.noBackupFilesDir.deleteRecursively()
    }
}
