package com.gmch.codexremote

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Uses processed test JPEGs and an isolated, scripted Codex server. */
@RunWith(AndroidJUnit4::class)
class MessagePhotosDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun photo(color: Int, width: Int = 500): ChatAttachment {
        val bmp = Bitmap.createBitmap(width, 640, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(color)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = 0xffffde9a.toInt() }
            drawCircle(width * .67f, 185f, 80f, paint)
            paint.color = 0xff245354.toInt()
            drawCircle(width * .8f, 860f, 520f, paint)
            paint.color = 0xff417772.toInt()
            drawCircle(0f, 800f, 450f, paint)
        }
        val bytes = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 85, bytes))
        bmp.recycle()
        return ChatAttachment.new(bytes.toByteArray(), "private-test-file.jpg")
    }

    private fun find(label: String): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label))
                return node
            for (index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
            return null
        }
        return visit(inst.uiAutomation.rootInActiveWindow)
    }

    private suspend fun waitFor(label: String) = withTimeout(9000) {
        while (find(label) == null) delay(80)
    }

    private suspend fun tap(label: String) {
        withTimeout(9000) {
            while (true) {
                inst.waitForIdleSync()
                var node = find(label)
                while (node != null && !node.isClickable) node = node.parent
                if (node != null && node.refresh() && node.isEnabled &&
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) break
                delay(80)
            }
        }
    }

    /** A screen tap exercises hit testing with the parent bubble and scroll gestures. */
    private suspend fun touch(label: String) {
        waitFor(label)
        inst.waitForIdleSync()
        val rect = Rect()
        checkNotNull(find(label)).getBoundsInScreen(rect)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                rect.exactCenterX(), rect.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            delay(65)
        }
    }

    private suspend fun shot(name: String, expectedSky: Int? = null) {
        inst.waitForIdleSync()
        // Accessibility can see the dialog before the window fade has finished.
        // Sample the same spot on successive frames, keeping the original RGB tolerance.
        val deadline = SystemClock.uptimeMillis() + 2_000
        var previous: Int? = null
        while (true) {
            val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
            try {
                val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2 - bitmap.width / 6)
                val stable = expectedSky == null || previous == pixel
                if (stable || SystemClock.uptimeMillis() >= deadline) {
                    File(inst.targetContext.cacheDir, "$name.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    if (expectedSky != null) {
                        assertTrue("Fullscreen preview did not settle", stable)
                        for (shift in listOf(16, 8, 0)) {
                            assertEquals("Wrong image in fullscreen preview", ((expectedSky shr shift) and 255).toDouble(),
                                ((pixel shr shift) and 255).toDouble(), 10.0)
                        }
                    }
                    return
                }
                previous = pixel
            } finally { bitmap.recycle() }
            delay(100)
        }
    }

    @Test fun editorToServerHistoryRetainsGalleryAndCaption(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        @Suppress("UNCHECKED_CAST")
        val flow = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
        val images = listOf(photo(0xff83b9dc.toInt()), photo(0xffe6a087.toInt(), 880))
        val bridge = FakeRpcBridge(vm).also { it.install() }
        val sent = AtomicReference<JSONObject>()
        val uploads = AtomicInteger()
        val thread = obj("id" to "s", "cwd" to "/work/gallery", "name" to "图片预览", "status" to obj("type" to "idle"))
        bridge.scripted["thread/resume"] = { obj("thread" to thread, "approvalPolicy" to "never",
            "sandbox" to obj("type" to "dangerFullAccess")) }
        bridge.scripted["fs/writeFile"] = { uploads.incrementAndGet(); obj() }
        bridge.scripted["turn/start"] = { sent.set(it.getJSONObject("params")); obj() }
        bridge.scripted["thread/read"] = { obj("thread" to thread) }
        bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/queue/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/items/list"] = {
            val params = sent.get()
            val item = obj("type" to "userMessage", "id" to "official",
                "clientId" to params.string("clientUserMessageId"), "content" to params.getJSONArray("input"))
            obj("data" to JSONArray().put(obj("item" to item)))
        }
        try {
            withContext(Dispatchers.Main) {
                flow.value = UiState(foreground = true, connected = true, selected = SessionInfo.parse(thread),
                    attachments = images)
                vm.draft("这两张图的配色怎么样？")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
                waitFor("查看图片 2")
                shot("draft-images")
                tap("查看图片 1")
                waitFor("图片预览 1")
                tap("下一张")
                waitFor("图片预览 2")
                tap("关闭预览")
                tap("发送消息")
                withTimeout(9000) { while (flow.value.items.isEmpty() || flow.value.outgoing.isNotEmpty()) delay(25) }
                assertEquals(2, uploads.get())
                assertTrue(flow.value.attachments.isEmpty())
                assertEquals(images.map { it.id }, flow.value.items.single().photos!!.ids)
                waitFor("查看图片 2")
                waitFor("这两张图的配色怎么样？")
                shot("sent-images")
                touch("查看图片 2")
                waitFor("图片预览 2")
                shot("sent-fullscreen", 0xffe6a087.toInt())
                tap("上一张")
                waitFor("图片预览 1")
                shot("sent-first", 0xff83b9dc.toInt())
                tap("关闭预览")
                withContext(Dispatchers.Main) { flow.value = flow.value.copy(attachments = images) }
                tap("移除图片")
                withTimeout(5000) { while (flow.value.attachments.size != 1) delay(20) }
                assertEquals(images.last().id, flow.value.attachments.single().id)
            }
        } finally {
            withContext(Dispatchers.Main) { vm.disconnect(); vm.viewModelScope.cancel() }
            bridge.close()
            app.noBackupFilesDir.deleteRecursively()
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            bridge.assertClean()
        }
    }

    @Test fun imageOnlyQueueReadsManagedJpegOnceAndShowsUnavailableForMissingFile(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        val bridge = FakeRpcBridge(vm).also { it.install() }
        val img = photo(0xffb7c8e0.toInt())
        val path = ImagePolicy.codexPath(img.id)
        val fileReads = AtomicInteger()
        val missingReads = AtomicInteger()
        bridge.scripted["fs/getMetadata"] = {
            if (it.getJSONObject("params").string("path") != path && missingReads.incrementAndGet() == 1)
                throw FakeRpcBridge.FakeRpcError(-32000, "missing")
            obj("isFile" to true, "isSymlink" to false, "sizeBytes" to img.bytes)
        }
        bridge.scripted["fs/readFile"] = { fileReads.incrementAndGet(); obj("dataBase64" to Base64.getEncoder().encodeToString(img.data)) }
        fun queued(id: String, path: String) = QueuedMessage.parse(obj("id" to id,
            "clientUserMessageId" to "c$id", "input" to messageInput("", listOf(path))))
        val queue = listOf(queued("1", path), queued("2", ImagePolicy.codexPath("00000000000000000000")))
        try {
            @Suppress("UNCHECKED_CAST")
            val flow = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
            flow.value = UiState(connected = true, foreground = true,
                selected = SessionInfo("s", "图片队列", "/work", "", "active", 0), queue = queue)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { PocketHelmTheme { RemoteApp(vm) } } }
                waitFor("待发送 2")
                tap("查看待发送消息")
                waitFor("查看图片 1")
                waitFor("图片不可用 · 点按重试")
                waitFor("已排队")
                assertNull(find("选择要跳转的消息"))
                shot("queued-images")
                touch("查看图片 1")
                waitFor("图片预览 1")
                assertEquals(1, fileReads.get())
                val item = TimelineItem.parse(obj("type" to "userMessage", "id" to "confirmed",
                    "clientId" to queue.first().clientId, "content" to messageInput("", listOf(path))))
                // The queue entry is replaced with a new LazyColumn key while the dialog is open.
                withContext(Dispatchers.Main) {
                    flow.value = flow.value.copy(queue = queue.drop(1), items = listOf(item))
                }
                inst.waitForIdleSync()
                delay(350)
                assertNotNull("Receipt replacement dismissed preview", find("图片预览 1"))
                shot("confirmed-fullscreen", 0xffb7c8e0.toInt())
                tap("关闭预览")
                tap("图片不可用 · 点按重试")
                withTimeout(5000) { while (fileReads.get() != 2 || find("图片不可用 · 点按重试") != null) delay(40) }
                assertEquals(2, missingReads.get())
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                waitFor("待发送 1")
                touch("查看图片 1")
                waitFor("图片预览 1")
                assertEquals(2, fileReads.get())
                tap("关闭预览")
            }
        } finally {
            withContext(Dispatchers.Main) { vm.disconnect(); vm.viewModelScope.cancel() }
            bridge.close()
            app.noBackupFilesDir.deleteRecursively()
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            bridge.assertClean()
        }
    }
}
