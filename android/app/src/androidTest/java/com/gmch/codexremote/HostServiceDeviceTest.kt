package com.gmch.codexremote

import java.net.Socket
import java.net.InetSocketAddress
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Connect only to TestPhoneFixture via the temporary adb reverse mapping. */
@RunWith(AndroidJUnit4::class)
class HostServiceDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private suspend fun wait(label: String): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && node.isEnabled &&
                (node.contentDescription?.toString() == label || node.text?.toString() == label)) return node
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        return withTimeoutOrNull(9000) {
            var node = find(inst.uiAutomation.rootInActiveWindow)
            while (node == null) { delay(80); node = find(inst.uiAutomation.rootInActiveWindow) }
            node
        } ?: error("找不到 $label")
    }
    private suspend fun click(label: String) {
        var node = wait(label)
        while (!node.isClickable && node.parent != null) node = node.parent
        assertTrue(label, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun hold(label: String) {
        var node = wait(label)
        while (!node.isLongClickable && node.parent != null) node = node.parent
        assertTrue("长按 $label", node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
    }

    @Test fun listOpenAndPromote(): Unit = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("fixturePort")?.toIntOrNull()
        org.junit.Assume.assumeTrue("Run scripts/android/host_test.py", port != null)
        fun stage(name: String) = inst.sendStatus(2, android.os.Bundle().apply { putString("stage", name) })
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress("127.0.0.1", checkNotNull(port)), 4000)
            socket.soTimeout = 15000
            stage("connected")
            val handle = vm.javaClass.getDeclaredMethod("handle", JSONObject::class.java).apply { isAccessible = true }
            val client = RpcClient(socket.inputStream, socket.outputStream, { event ->
                withContext(Dispatchers.Main) { handle.invoke(vm, event) }
            }, {})
            assertEquals(1, client.initialize().getInt("pockethelm"))
            stage("initialized")
            vm.javaClass.getDeclaredField("rpc").apply { isAccessible = true }.set(vm, client)
            @Suppress("UNCHECKED_CAST")
            val flow = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
            val rows = client.call("thread/list", obj("limit" to 30)).getJSONArray("data").objects().map { SessionInfo.parse(it) }
            stage("list")
            flow.value = UiState(useHost = true, foreground = true, connected = true, sessions = rows)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
                click("检查图片加载")
                wait("已检查缩略图")
                stage("history")
                wait("待发送 1")
                withTimeout(5000) { while (flow.value.editorLoading || flow.value.historyLoading) delay(50) }
                withContext(Dispatchers.Main) { vm.draft("保留这份草稿") }
                hold("先检查内存")
                stage("queue")
                click("编辑")
                val editor = wait("先检查内存")
                assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "先检查图片缓存")
                }))
                click("保存")
                withTimeout(8000) { while (flow.value.busy || flow.value.queue.singleOrNull()?.text != "先检查图片缓存") delay(60) }
                assertEquals("保留这份草稿", flow.value.draft)
                stage("edited")
                wait("先检查图片缓存")
                inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                click("插入")
                try {
                    wait("已收到：先检查图片缓存")
                } catch (e: IllegalStateException) {
                    val state = flow.value
                    throw AssertionError("history=${state.items.map { it.text }} queue=${state.queue.map { it.hostState }} " +
                        "error=${state.error} sync=${state.historyError} loading=${state.historyLoading}", e)
                }
                // The fixture changes the existing message without sending a native delta.
                wait("内存检查通过")
                stage("caught-up")
                assertEquals("保留这份草稿", flow.value.draft)
                assertTrue(flow.value.queue.isEmpty())
                assertEquals("run", flow.value.selected?.activeTurnId)
            }
        } finally {
            withContext(Dispatchers.Main) { vm.disconnect(); vm.viewModelScope.cancel() }
            socket.close()
            app.noBackupFilesDir.deleteRecursively()
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }
}
