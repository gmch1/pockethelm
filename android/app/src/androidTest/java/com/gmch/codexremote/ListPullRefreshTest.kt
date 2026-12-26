package com.gmch.codexremote

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CompletableDeferred
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListPullRefreshTest {
    @Test fun pullRefreshWorksForBothEnginesAndEmptyListsWithoutDuplicateRequests() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val busy = mutableStateOf(false)
        val connected = mutableStateOf(true)
        val engine = mutableStateOf("sample")
        val sessions = mutableStateOf(emptyList<WorkspaceSession>())
        var calls = 0
        var result = CompletableDeferred<Boolean>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                PocketHelmTheme {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        WorkspaceListPage(engine.value, {}, sessions.value, connected.value, busy.value,
                            false, false, {}, {}, {}, { calls++; result.await() }, null, null, {}, { _, _ -> }, {})
                    }
                }
            } }
            fun swipe() {
                instrumentation.waitForIdleSync()
                val bounds = android.graphics.Rect()
                val deadline = SystemClock.uptimeMillis() + 10000
                var root = instrumentation.uiAutomation.rootInActiveWindow
                while (root == null && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(100)
                    root = instrumentation.uiAutomation.rootInActiveWindow
                }
                assertNotNull("Activity accessibility tree is ready", root)
                root!!.getBoundsInScreen(bounds)
                val down = SystemClock.uptimeMillis()
                val x = bounds.exactCenterX()
                val start = bounds.top + bounds.height() * 0.35f
                val end = bounds.top + bounds.height() * 0.80f
                for (i in 0..30) {
                    val action = when(i) { 0 -> MotionEvent.ACTION_DOWN; 30 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, start + (end-start)*i/30f, 0)
                    try { instrumentation.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
                    SystemClock.sleep(20)
                }
                SystemClock.sleep(600)
                instrumentation.waitForIdleSync()
            }
            fun node(label: String): AccessibilityNodeInfo? {
                fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (n == null || !n.refresh()) return null
                    if (n.isVisibleToUser && (n.contentDescription?.toString() == label || n.text?.toString() == label)) return n
                    for (index in 0 until n.childCount) find(n.getChild(index))?.let { return it }
                    return null
                }
                return find(instrumentation.uiAutomation.rootInActiveWindow)
            }
            fun expect(label: String, expected: Boolean = true) {
                val end = SystemClock.uptimeMillis() + 4000
                while (SystemClock.uptimeMillis() < end) {
                    if ((node(label) != null) == expected) return
                    SystemClock.sleep(70)
                }
                fail("$label visibility should be $expected")
            }
            fun tap(label: String) {
                expect(label)
                var target = node(label)
                while (target != null && !target.isClickable) target = target.parent
                assertTrue("Tap $label", target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            }
            swipe()
            assertEquals("Empty sample list can refresh", 1, calls)
            expect("刷新中…")
            swipe()
            assertEquals("A manual refresh is already running", 1, calls)
            result.complete(true)
            expect("已刷新")
            expect("下拉刷新指示器", false)
            instrumentation.runOnMainSync {
                engine.value = "codex"
                sessions.value = listOf(WorkspaceSession("one", "测试会话", "/test", "test", "", 0))
            }
            SystemClock.sleep(400)
            // Even an immediate result that never changes 'busy' must retract the spinner.
            swipe()
            assertEquals(2, calls)
            expect("已刷新")
            expect("下拉刷新指示器", false)
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(instrumentation.targetContext.cacheDir, "after-refresh.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
            expect("1 个会话")
            result = CompletableDeferred<Boolean>().apply { complete(false) }
            swipe()
            assertEquals(3, calls)
            expect("下拉刷新指示器", false)
            expect("刷新未完成")
            expect("已刷新", false)
            instrumentation.runOnMainSync { busy.value = true }
            swipe()
            assertEquals(3, calls)
            result = CompletableDeferred()
            instrumentation.runOnMainSync { busy.value = false }
            tap("列表菜单")
            tap("刷新")
            expect("刷新中…")
            assertEquals(4, calls)
            instrumentation.runOnMainSync { connected.value = false }
            expect("刷新中…", false)
            result.complete(true)
            expect("已刷新", false)
            SystemClock.sleep(400)
            swipe()
            assertEquals("Offline gesture cannot submit requests", 4, calls)
            expect("下拉刷新指示器", false)
        }
    }
}
