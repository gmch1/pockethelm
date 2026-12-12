package com.gmch.codexremote

import android.view.accessibility.AccessibilityNodeInfo
import com.gmch.codexremote.app.AppViewModel
import com.gmch.codexremote.engines.dsh.DshOpenSession
import kotlinx.coroutines.flow.MutableStateFlow
import com.gmch.codexremote.app.LocalEngineDescriptors
import com.gmch.codexremote.engines.contract.EngineDescriptor
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose rendering and accessibility actions on the device, with synthetic history. */
@RunWith(AndroidJUnit4::class)
class ReadingUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            found.add(node)
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(instrumentation.uiAutomation.rootInActiveWindow)
        return found
    }
    private fun matching(text: String) = nodes().filter { it.isVisibleToUser && (it.text?.toString()?.contains(text) == true || it.contentDescription?.toString() == text) }
    private fun await(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(100)
        }
        assertTrue("Expected UI state was not reached", predicate())
    }
    private fun click(text: String) {
        await { matching(text).isNotEmpty() }
        var node: AccessibilityNodeInfo? = matching(text).first()
        while (node != null && !node.isClickable) node = node.parent
        assertNotNull("No clickable node for $text", node)
        assertTrue(node!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    @Test fun failedBubbleStaysBeforeLaterReplyAndRemovalKeepsUncertain() {
        val failed = OutgoingMessage("s", "failed", "旧失败文本", OutgoingState.FAILED,
            precedingItemIds = emptyList())
        val uncertain = OutgoingMessage("s", "unknown", "待确认文本", OutgoingState.UNCERTAIN)
        val outgoing = mutableStateOf(listOf(failed, uncertain))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                PocketHelmTheme {
                    ChatTimeline("Codex", listOf(
                        TimelineItem("user", "userMessage", "后续成功消息"),
                        TimelineItem("answer", "agentMessage", "后续回复")), outgoing.value, emptyList(),
                        false, false, null, true, false, Modifier.fillMaxSize(), {}, {}, { _, _ -> },
                        dismissFailed = { m -> outgoing.value = outgoing.value.filterNot { it.clientId == m.clientId } })
                }
            } }
            await { matching("旧失败文本").isNotEmpty() && matching("后续回复").isNotEmpty() }
            fun top(text: String): Int = matching(text).minOf { node ->
                android.graphics.Rect().also { node.getBoundsInScreen(it) }.top
            }
            val failedTop = top("旧失败文本"); val userTop = top("后续成功消息"); val replyTop = top("后续回复")
            assertTrue("failed=$failedTop user=$userTop reply=$replyTop",
                failedTop < userTop && userTop < replyTop)
            assertTrue(matching("发送失败").isNotEmpty())
            // The removal moved into the bubble's own overflow menu (消息操作); the failed
            // bubble is the first row, so the first menu button belongs to it.
            click("消息操作")
            click("移除失败记录")
            // The popup temporarily owns the accessibility root while dismissing.
            // Wait for the callback and the remaining chat content, not absence alone.
            await { outgoing.value == listOf(uncertain) && matching("旧失败文本").isEmpty() &&
                matching("后续回复").isNotEmpty() && matching("待确认文本").isNotEmpty() &&
                matching("移除失败记录").isEmpty() }
            assertTrue(matching("后续回复").isNotEmpty())
            assertTrue(matching("待确认文本").isNotEmpty())
            assertTrue(matching("移除失败记录").isEmpty())
        }
    }

    private fun captureList(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val folder = java.io.File(instrumentation.targetContext.cacheDir, "list-review").apply { mkdirs() }
        try { java.io.File(folder, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        } } finally { bitmap.recycle() }
    }

    private fun tabSelected(label: String): Boolean {
        var node: AccessibilityNodeInfo? = matching(label).firstOrNull { it.text?.toString() == label }
        // Android exposes an already-selected Tab as selected but not clickable.
        while (node != null) {
            if (node.isSelected) return true
            node = node.parent
        }
        return false
    }

    @Test fun processRowsStayInlineOpenDetailsAndFlagFailures() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val process = listOf(TimelineItem("r", "reasoning", "测试思考摘要"),
                TimelineItem("c", "commandExecution", "$ printf fixture\nfixture output", "completed"),
                TimelineItem("f", "fileChange", "fixture.patch", "failed"),
                TimelineItem("a", "agentMessage", "正文结论保留"))
            scenario.onActivity { activity -> activity.setContent {
                PocketHelmTheme {
                    var details by remember { mutableStateOf("") }
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        ChatTimeline("Codex", process, emptyList(), emptyList(),
                            false, false, null, true, false, Modifier.weight(1f).fillMaxWidth(), {}, {},
                            { _, text -> details = text })
                        if (details.isNotEmpty()) Text("详情：$details")
                    }
                }
            } }
            await { matching("正文结论保留").isNotEmpty() }
            // Codex-style inline rows: every process item is its own gray row, no collapsed group.
            assertTrue(matching("已运行 printf fixture").isNotEmpty())
            assertTrue(matching("失败：fixture.patch").isNotEmpty())
            assertTrue(matching("工作过程").isEmpty())
            // A settled reasoning summary renders as a bold header, not a card.
            assertTrue(matching("测试思考摘要").isNotEmpty())
            click("已运行 printf fixture")
            await { matching("详情：").isNotEmpty() }
            assertTrue(matching("fixture output").isNotEmpty())
        }
    }

    @Test fun timelineOpensAtTailAndStickyQuestionJumpsBack() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val history = listOf(TimelineItem("u", "userMessage", "定位用户问题")) +
                (1..30).map { TimelineItem("t$it", "mcpToolCall", "hidden command $it", "completed") } +
                TimelineItem("a", "agentMessage", (1..40).joinToString("\n") { "这是第 $it 行回答内容" })
            scenario.onActivity { activity -> activity.setContent {
                PocketHelmTheme {
                    ChatTimeline("Codex", history, emptyList(), emptyList(),
                        false, false, null, true, false, Modifier.fillMaxSize().safeDrawingPadding(),
                        {}, {}, { _, _ -> })
                }
            } }
            // Opens at the tail: the latest answer is visible, no collapsed activity group exists.
            await { matching("这是第 40 行回答内容").isNotEmpty() && matching("工作过程").isEmpty() }
            assertTrue(matching("定位用户问题").size == 1)
            click("定位用户问题")
            await { matching("定位用户问题").size >= 2 && matching("已完成：hidden command 1").isNotEmpty() }
            click("回到最新")
            await { matching("定位用户问题").size == 1 && matching("这是第 40 行回答内容").isNotEmpty() }
        }
    }
    @Test fun dshHiddenActiveRowOpensFromListAndDraftSurvivesNavigation() {
        val fixture = TestPrefsApp(java.util.UUID.randomUUID().toString()).apply { attach(instrumentation.targetContext) }
        lateinit var vm: DshViewModel
        lateinit var app: AppViewModel
        val session = DshOpenSession("a", "/work/本地活动会话")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    app = AppViewModel(fixture)
                    vm = DshViewModel(fixture)
                    @Suppress("UNCHECKED_CAST")
                    val state = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }
                        .get(vm) as MutableStateFlow<DshState>
                    state.value = DshState(connected = true, sessionsFresh = true,
                        sessions = listOf(DshSessionRow("b", "/work/其他会话")),
                        links = mapOf("a" to DshSessionLink(session, DshSessionPhase.Ready)))
                    activity.setContent {
                        PocketHelmTheme {
                            CompositionLocalProvider(LocalEngineDescriptors provides listOf(EngineDescriptor("dsh", "DeepSeek · 实验"))) {
                                Column(Modifier.fillMaxSize().safeDrawingPadding()) { DshScreen(vm, app) }
                            }
                        }
                    }
                }
                click("本地活动会话")
                await { matching("发送消息").isNotEmpty() }
                instrumentation.runOnMainSync { vm.draft("验证恢复草稿") }
                await { matching("验证恢复草稿").isNotEmpty() }
                click("返回会话")
                await { matching("其他会话").isNotEmpty() }
                click("本地活动会话")
                await { matching("验证恢复草稿").isNotEmpty() }
                assertTrue(vm.state.value.sessionReady)
                assertEquals("a", vm.state.value.selected?.id)
            }
        } finally {
            instrumentation.runOnMainSync { vm.viewModelScope.cancel(); app.viewModelScope.cancel() }
            fixture.noBackupFilesDir.deleteRecursively()
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
        }
    }

    @Test fun retiredEngineSelectionOpensCodexAndCanSwitchToDeepSeek() {
        val fixture = TestPrefsApp(java.util.UUID.randomUUID().toString()).apply { attach(instrumentation.targetContext) }
        val vault = Vault(fixture)
        vault.put("ui:engine", "zcode")
        var cancelModels = {}
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val codex = RemoteViewModel(fixture)
                    val dsh = DshViewModel(fixture)
                    cancelModels = { codex.viewModelScope.cancel(); dsh.viewModelScope.cancel() }
                    codex.tab(0)
                    activity.setContent { PocketHelmTheme { EngineApp(codex, dsh) } }
                }
                await { tabSelected("Codex") }
                assertTrue(matching("ZCode").isEmpty())
                click("DeepSeek · 实验")
                await { tabSelected("DeepSeek · 实验") }
                assertEquals("dsh", vault.get("ui:engine"))
                click("Codex")
                await { tabSelected("Codex") }
                assertEquals("codex", vault.get("ui:engine"))
            }
        } finally {
            instrumentation.runOnMainSync { cancelModels() }
            fixture.noBackupFilesDir.deleteRecursively()
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
        }
    }

    @Test fun listMenuSortAndSearchReturnToTopAndProjectSheetScrolls() {
        val added = java.util.concurrent.atomic.AtomicBoolean(false)
        val data = (0 until 35).map { i -> WorkspaceSession("s$i", "测试会话%02d".format(i),
            "/test/project%02d".format(i), "项目%02d".format(i), if (i % 2 == 0) "执行中" else "已完成", 1000L + i) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                PocketHelmTheme {
                    var engine by remember { mutableStateOf("codex") }
                    CompositionLocalProvider(LocalEngineDescriptors provides listOf(EngineDescriptor("codex", "Codex"), EngineDescriptor("dsh", "DeepSeek · 实验"))) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        WorkspaceListPage(engine, { require(it in setOf("codex", "dsh")); engine = it },
                            data, connected = true, busy = false, canCreate = true, canOpen = true,
                            open = {}, create = {}, reconnect = {}, refresh = {}, addProject = { added.set(true) },
                            error = null, dismissError = {}, detail = { _, _ -> }, selectTab = {})
                    }
                    }
                }
            } }
            await { matching("测试会话34").isNotEmpty() }
            captureList("list")
            assertTrue(tabSelected("Codex")); assertFalse(tabSelected("DeepSeek · 实验"))
            click("DeepSeek · 实验")
            await { tabSelected("DeepSeek · 实验") }; assertFalse(tabSelected("Codex"))
            fun scroll(): Boolean {
                val scroller = nodes().lastOrNull { node -> node.isVisibleToUser && node.isScrollable &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
                val moved = scroller?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
                instrumentation.waitForIdleSync()
                return moved
            }
            repeat(3) { assertTrue(scroll()); Thread.sleep(350) }
            await { matching("测试会话34").isEmpty() }
            click("列表菜单"); await { matching("较早活动优先").isNotEmpty() }; click("较早活动优先")
            await { matching("测试会话00").isNotEmpty() }
            repeat(2) { assertTrue(scroll()); Thread.sleep(350) }
            click("搜索会话")
            await { nodes().any { it.isEditable && it.isFocused } }
            val editor = nodes().first { it.isEditable && it.isVisibleToUser }
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "会话34")
            }))
            assertTrue(editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
            await { matching("1 个会话").isNotEmpty() && matching("测试会话34").isNotEmpty() }
            captureList("search")
            click("退出搜索")
            await { matching("35 个会话").isNotEmpty() }
            click("筛选项目")
            await { matching("关闭项目列表").isNotEmpty() && matching("添加项目").isNotEmpty() }
            Thread.sleep(350) // Capture the settled sheet, not its entrance animation.
            captureList("projects")
            // Long lists must scroll while the add action stays reachable.
            assertTrue(matching("添加项目").isNotEmpty())
            for (attempt in 0 until 20) {
                // Accessibility removes the forward action at the boundary before
                // its next tree snapshot exposes the final row. Verify that row below.
                if (matching("项目34").isNotEmpty() || !scroll()) break
                Thread.sleep(350)
            }
            await { matching("项目34").isNotEmpty() }
            captureList("projects-end")
            click("添加项目")
            await { added.get() && matching("关闭项目列表").isEmpty() }
        }
    }

}
