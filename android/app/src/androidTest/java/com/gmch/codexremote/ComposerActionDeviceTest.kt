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
            if (node == null) return
            if (node.isVisibleToUser && node.contentDescription?.toString() in setOf("发送消息", "停止执行")) result += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun expect(label: String, enabled: Boolean? = null) {
        val until = System.nanoTime() + 8_000_000_000L
        fun matches(): Boolean {
            val nodes = actions()
            return nodes.size == 1 && nodes.single().contentDescription.toString() == label &&
                (enabled == null || nodes.single().isEnabled == enabled)
        }
        while (!matches() && System.nanoTime() < until) Thread.sleep(50)
        assertTrue("Expected only $label, enabled=$enabled", matches())
    }
    @Test fun textAndAttachmentDraftsReplaceStopWithoutBypassingSendGates() {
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
            expect("发送消息") // Disabled send stays a send; it must never turn into stop.
            inst.runOnMainSync { canSend.value = true }
            expect("发送消息")
            inst.runOnMainSync { draft.value = " \n\t" }
            expect("停止执行", true)
            inst.runOnMainSync { attachments.value = listOf(ChatAttachment("image", byteArrayOf(1), "test.jpg")) }
            expect("发送消息")
            inst.runOnMainSync { attachments.value = emptyList(); canStop.value = false }
            expect("停止执行", false)
            inst.runOnMainSync { active.value = false; canSend.value = false }
            expect("发送消息")
            assertEquals(0, sends); assertEquals(0, stops)
        }
    }
}
