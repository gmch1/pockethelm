package com.gmch.codexremote

import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MessageTimeDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val time = Instant.parse("2026-11-05T16:30:00Z").toEpochMilli()
    private fun text(): String {
        val result = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) { if (n == null) return; if (n.isVisibleToUser) result += n.text?.toString().orEmpty(); for (i in 0 until n.childCount) walk(n.getChild(i)) }
        walk(inst.uiAutomation.rootInActiveWindow); return result.joinToString("\n")
    }
    @Test fun bubblesShowRealReceiptsAndNeverInventQueueTimes() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { PocketHelmTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.25f)) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        ConversationRow(WorkspaceSession("s","时间展示测试","/test","test","空闲",time), true) {}
                        // Codex-style rows carry no per-row time; the receipt states the delivery.
                        UserBubble("这条消息何时发送？", receipt = "已接收", receiptFailed = false,
                            actions = emptyList(), truncated = false) { _, _ -> }
                        UserBubble("待确认的提交", receipt = "结果待确认", receiptFailed = true,
                            actions = emptyList(), truncated = false) { _, _ -> }
                        // A restored queue record has no submitted time — the label must not invent one.
                        UserBubble("旧排队记录", receipt = "已排队", receiptFailed = false,
                            actions = emptyList(), truncated = false) { _, _ -> }
                    }
                }
            } } }
            val deadline = System.nanoTime() + 10_000_000_000
            while (!text().contains("已排队") && System.nanoTime() < deadline) Thread.sleep(30)
            val actual = text()
            assertTrue(actual.contains("更新于 ${messageTime(time)}"))
            assertTrue(actual.contains("已接收"))
            assertTrue(actual.contains("结果待确认"))
            assertTrue(actual.contains("已排队"))
            // Neither the epoch nor a fabricated submission time may surface.
            assertFalse(actual.contains("提交时间未提供"))
            assertFalse(actual.contains("1970"))
            assertFalse(actual.contains("01-01"))
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(inst.targetContext.cacheDir, "message-time-review.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
    }
    @Test fun codexStreamKeepsOriginalStartTimeThroughCompletion() = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        lateinit var vm: RemoteViewModel
        inst.runOnMainSync { vm = RemoteViewModel(app) }
        fun field(name: String) = RemoteViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        (field("restoreJob").get(vm) as Job).join()
        try {
            inst.runOnMainSync {
                @Suppress("UNCHECKED_CAST") val state = field("mutable").get(vm) as MutableStateFlow<UiState>
                state.value = state.value.copy(selected = SessionInfo("s", "test", "/test", "", "idle", 0))
                val handle = RemoteViewModel::class.java.getDeclaredMethod("handle", org.json.JSONObject::class.java).apply { isAccessible = true }
                handle.invoke(vm, obj("method" to "item/started", "params" to obj("threadId" to "s", "startedAtMs" to time,
                    "item" to obj("id" to "a", "type" to "agentMessage", "text" to "start"))))
                handle.invoke(vm, obj("method" to "item/completed", "params" to obj("threadId" to "s", "completedAtMs" to time + 60_000,
                    "item" to obj("id" to "a", "type" to "agentMessage", "text" to "done"))))
                val timeline = (field("workspace").get(vm) as com.gmch.codexremote.application.CodexWorkspace).thread("s").items
                assertEquals(time, timeline.getValue("a").timestampMs)
            }
        } finally {
            inst.runOnMainSync { vm.viewModelScope.cancel() }
            app.noBackupFilesDir.deleteRecursively()
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }
}
