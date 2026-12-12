package com.gmch.codexremote

import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComposerActionDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun actions(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || !node.refresh()) return
            if (node.isVisibleToUser && node.contentDescription?.toString() in setOf("发送消息", "停止执行")) result += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun expect(label: String, enabled: Boolean? = null, withStop: Boolean = false) {
        val until = System.nanoTime() + 8_000_000_000L
        fun matches(): Boolean {
            inst.waitForIdleSync()
            val nodes = actions()
            val action = nodes.singleOrNull { it.contentDescription.toString() == label } ?: return false
            // Compose may expose the description on a non-actionable child. Read the
            // enabled state of the owning button, including when clicks are disabled.
            var button = action
            while (button.isEnabled && !button.isClickable && button.className != "android.widget.Button") {
                button = button.parent ?: return false
                if (!button.refresh()) return false
            }
            val labels = if (withStop) setOf(label, "停止执行") else setOf(label)
            return nodes.size == labels.size && nodes.map { it.contentDescription.toString() }.toSet() == labels &&
                (enabled == null || button.isEnabled == enabled)
        }
        while (System.nanoTime() < until) {
            if (matches()) return
            Thread.sleep(80)
        }
        fail("Expected $label withStop=$withStop enabled=$enabled; got " +
            actions().map { listOf(it.contentDescription, it.isEnabled, it.className, it.isClickable, it.parent?.isEnabled) })
    }
    @Test fun composerWithoutSteerKeepsIndependentStopAndSendGates() {
        val draft = mutableStateOf("")
        val attachments = mutableStateOf(emptyList<ChatAttachment>())
        val active = mutableStateOf(true)
        val canSend = mutableStateOf(false)
        val canStop = mutableStateOf(true)
        var sends = 0; var stops = 0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { PocketHelmTheme {
                ChatComposer(draft.value, { draft.value = it }, false, canSend.value, { sends++ },
                    attachments = attachments.value, inFlight = active.value,
                    stop = if (canStop.value) ({ stops++ }) else null)
            } } }
            expect("停止执行", true)
            inst.runOnMainSync { draft.value = "后续任务" }
            expect("发送消息", false, withStop = true)
            inst.runOnMainSync { canSend.value = true }
            expect("发送消息", true, withStop = true)
            inst.runOnMainSync { draft.value = " \n\t" }
            expect("停止执行", true)
            inst.runOnMainSync { attachments.value = listOf(ChatAttachment("image", byteArrayOf(1), "test.jpg")) }
            expect("发送消息", true, withStop = true)
            inst.runOnMainSync { attachments.value = emptyList(); canStop.value = false }
            expect("停止执行", false)
            inst.runOnMainSync { active.value = false; canSend.value = false }
            expect("发送消息")
            assertEquals(0, sends); assertEquals(0, stops)
        }
    }
}
