package com.gmch.codexremote

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gmch.codexremote.application.OutgoingLedger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ReceiptMarkdownDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun field(vm: RemoteViewModel, name: String) = vm.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun invoke(vm: RemoteViewModel, name: String, value: String) = vm.javaClass.getDeclaredMethod(name, String::class.java).apply { isAccessible = true }.invoke(vm, value)
    private fun event(vm: RemoteViewModel, value: JSONObject) = vm.javaClass.getDeclaredMethod("handle", JSONObject::class.java).apply { isAccessible = true }.invoke(vm, value)
    private suspend fun until(block: () -> Boolean) = withTimeout(8_000) { while (!block()) delay(20) }
    private suspend fun awaitReceipt(vm: RemoteViewModel) {
        val recovery=field(vm,"recovery").get(vm) as SessionRecovery
        withTimeout(8_000) { while(withContext(Dispatchers.Main) { "receipt" in recovery.activeLanes() }) delay(20) }
    }
    private suspend fun fixture(stateKind: OutgoingState, block: suspend (RemoteViewModel, MutableStateFlow<UiState>, FakeRpcBridge, Vault) -> Unit) {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        (field(vm, "restoreJob").get(vm) as Job).join()
        @Suppress("UNCHECKED_CAST") val state = field(vm,"mutable").get(vm) as MutableStateFlow<UiState>
        val bridge = FakeRpcBridge(vm).also { it.install() }
        val vault = Vault(app)
        try {
            withContext(Dispatchers.Main) {
                state.value = UiState(connected=true, foreground=true, selected=SessionInfo("s","test","/test","","idle",0),
                    items=listOf(TimelineItem("answer","agentMessage","任务完成")))
                val timeline = (field(vm, "workspace").get(vm) as com.gmch.codexremote.application.CodexWorkspace)
                    .thread("s").items
                timeline["answer"] = state.value.items.single()
                val ledger = field(vm,"outgoingLedger").get(vm) as OutgoingLedger
                ledger.add(OutgoingKey(state.value.profile.identity,"s"),OutgoingMessage("s","command","测试问题",stateKind,precedingItemIds=emptyList()))
                if (stateKind==OutgoingState.UNCERTAIN) {
                    val pending = obj("clientId" to "command","text" to "测试问题")
                    state.value=state.value.copy(uncertain=pending)
                    vault.put("pending:${state.value.profile.identity}:s",pending.toString())
                }
            }
            block(vm,state,bridge,vault)
        } finally {
            withContext(Dispatchers.Main) { vm.viewModelScope.cancel() }
            bridge.close(); bridge.assertClean()
            app.noBackupFilesDir.deleteRecursively(); inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }
    private fun formal(client: String = "command") = obj("id" to "formal", "type" to "userMessage", "clientId" to client,
        "content" to JSONArray().put(obj("type" to "text","text" to "测试问题")))
    @Test fun exactCompletionEvidenceSettlesDispatchedSendWhileAckIsMissing() = runBlocking {
        fixture(OutgoingState.SENDING) { vm, state, bridge, vault ->
            val pending = obj("clientId" to "command", "text" to "测试问题")
            val key = OutgoingKey(state.value.profile.identity, "s")
            vault.put("pending:${key.env}:s", pending.toString())
            var lookups = 0
            bridge.scripted["thread/items/list"] = {
                lookups++
                obj("data" to JSONArray().put(obj("item" to formal())))
            }
            withContext(Dispatchers.Main) {
                @Suppress("UNCHECKED_CAST")
                val owners = field(vm, "submitting").get(vm) as MutableMap<OutgoingKey, String>
                owners[key] = "command"
                state.value = state.value.copy(sending = true, uncertain = pending)
                event(vm, obj("method" to "turn/completed", "params" to obj("threadId" to "s",
                    "turn" to obj("id" to "t", "status" to "completed"))))
            }
            until { state.value.outgoing.singleOrNull()?.confirmedItem != null }
            assertEquals(1, lookups)
            assertNull(state.value.uncertain)
            assertFalse(state.value.sending)
            assertNull(vault.get("pending:${key.env}:s"))
        }
    }

    @Test fun queueEvidenceIndependentlySettlesWhenHistoryFails() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm, state, bridge, vault ->
            val meta = obj("thread" to obj("id" to "s", "cwd" to "/test", "status" to obj("type" to "active")))
            bridge.scripted["thread/read"] = { meta }
            bridge.scripted["thread/resume"] = { meta }
            bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
            bridge.scripted["thread/items/list"] = { throw FakeRpcBridge.FakeRpcError(-32000, "unavailable") }
            bridge.scripted["thread/queue/list"] = { obj("data" to JSONArray().put(obj("id" to "q",
                "clientUserMessageId" to "command", "input" to messageInput("", listOf("/tmp/hidden.jpg"))))) }
            withContext(Dispatchers.Main) { vm.retryHistory() }
            until { state.value.uncertain == null && state.value.recoveryPhase == RecoveryPhase.Failed }
            assertEquals("[图片]", state.value.queue.single().text)
            assertNull(vault.get("pending:${state.value.profile.identity}:s"))
        }
    }

    @Test fun exactHistoryUnlocksDraftEvenIfQueueFails() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm, state, bridge, vault ->
            val meta = obj("thread" to obj("id" to "s", "cwd" to "/test", "status" to obj("type" to "idle")))
            bridge.scripted["thread/read"] = { meta }
            bridge.scripted["thread/resume"] = { meta }
            bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
            bridge.scripted["thread/items/list"] = { obj("data" to JSONArray().put(obj("item" to formal()))) }
            bridge.scripted["thread/queue/list"] = { throw FakeRpcBridge.FakeRpcError(-32000, "queue unavailable") }
            withContext(Dispatchers.Main) { vm.retryHistory() }
            until { state.value.queueError != null && state.value.uncertain == null }
            assertEquals("command", state.value.items.single().clientId)
            assertNull(state.value.uncertain)
            assertNull(state.value.historyError)
            assertNull(vault.get("pending:${state.value.profile.identity}:s"))
        }
    }

    @Test fun lateConfirmationOnlyClearsOriginalAttachmentAndRevision() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm, state, _, vault ->
            val image = ChatAttachment.new(byteArrayOf(1), "submitted")
            val next = ChatAttachment.new(byteArrayOf(2), "new")
            val path = ImagePolicy.codexPath(image.id)
            val pending = state.value.uncertain!!.put("imagePaths", JSONArray().put(path)).put("draftRevision", "old")
            vault.put("pending:${state.value.profile.identity}:s", pending.toString())
            withContext(Dispatchers.Main) {
                vm.draft("测试问题") // same wording, different editor revision
                state.value = state.value.copy(attachments = listOf(image, next))
                val user = formal().apply { getJSONArray("content").put(imageInput(path)) }
                event(vm, obj("method" to "item/completed", "params" to obj("threadId" to "s", "item" to user)))
            }
            until { state.value.uncertain == null }
            assertEquals("测试问题", state.value.draft)
            assertEquals(listOf(next.id), state.value.attachments.map { it.id })
        }
    }

    @Test fun lateDiffAndCompletionAreScopedToTheirOwnTurn() = runBlocking {
        fixture(OutgoingState.SENDING) { vm, state, _, _ ->
            withContext(Dispatchers.Main) {
                fun turn(id: String, status: String) = obj("threadId" to "s", "turn" to obj("id" to id, "status" to status))
                fun diff() = event(vm, obj("method" to "turn/diff/updated",
                    "params" to obj("threadId" to "s", "turnId" to "A", "diff" to "A diff")))
                event(vm, obj("method" to "turn/started", "params" to turn("A", "inProgress")))
                diff()
                assertEquals("A diff", state.value.diff)
                event(vm, obj("method" to "turn/started", "params" to turn("B", "inProgress")))
                diff()
                event(vm, obj("method" to "turn/completed", "params" to turn("A", "completed")))
                assertEquals("B", state.value.selected!!.activeTurnId)
                assertEquals("", state.value.diff)
                assertEquals("A diff", state.value.previousDiffs["A"])
            }
        }
    }

    @Test fun completionRecoversOffWindowUserMessageWithoutTailReceipt() = runBlocking {
        fixture(OutgoingState.ACCEPTED) { vm,state,bridge,_ ->
            var reads = 0
            bridge.scripted["thread/items/list"] = { req ->
                reads++
                val params=req.getJSONObject("params")
                assertEquals("turn",params.string("turnId"));assertEquals("asc",params.string("sortDirection"))
                obj("data" to JSONArray().put(obj("item" to formal())))
            }
            withContext(Dispatchers.Main) { event(vm,obj("method" to "turn/completed","params" to obj("threadId" to "s","turn" to obj("id" to "turn","status" to "completed")))) }
            until { state.value.outgoing.singleOrNull()?.confirmedItem != null }
            val rows=buildChatRows(state.value.items,state.value.outgoing)
            assertEquals(listOf("formal","answer"),rows.map { it.key });assertNull(rows.first().outgoing)
            assertEquals(1,reads)
            withContext(Dispatchers.Main) { event(vm,obj("method" to "item/completed","params" to obj("threadId" to "s","item" to formal()))) }
            until { state.value.outgoing.isEmpty() }
            assertEquals(1,state.value.items.count { it.id=="formal" })
            assertEquals(listOf("formal","answer"),state.value.items.map { it.id })
        }
    }
    @Test fun exactEvidenceClearsUnknownButSameTextDoesNot() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm,state,bridge,vault ->
            bridge.scripted["thread/items/list"]={obj("data" to JSONArray().put(obj("item" to formal("different"))))}
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            awaitReceipt(vm)
            assertNotNull(state.value.uncertain)
            assertEquals(OutgoingState.UNCERTAIN,state.value.outgoing.single().state)
            bridge.scripted["thread/items/list"]={obj("data" to JSONArray().put(obj("item" to formal())))}
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            until { state.value.uncertain==null }
            assertNull(vault.get("pending:${state.value.profile.identity}:s"))
            assertEquals("formal",state.value.outgoing.single().confirmedItem!!.id)
        }
    }
    @Test fun lookupFailurePreservesUnknownAndDoesNotWriteErrorBanner() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm,state,bridge,vault ->
            bridge.scripted["thread/items/list"]={throw FakeRpcBridge.FakeRpcError(-32000,"read failed")}
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            awaitReceipt(vm)
            assertNotNull(state.value.uncertain);assertNotNull(vault.get("pending:${state.value.profile.identity}:s"))
            assertNull(state.value.error);assertNull(state.value.outgoing.single().confirmedItem)
        }
    }
    @Test fun cancelledLookupCannotApplyToAnotherConversation() = runBlocking {
        fixture(OutgoingState.ACCEPTED) { vm,state,bridge,_ ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            bridge.scripted["thread/items/list"]={ entered.countDown();check(release.await(5,TimeUnit.SECONDS));obj("data" to JSONArray().put(obj("item" to formal()))) }
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                withContext(Dispatchers.Main) { vm.back();state.value=state.value.copy(selected=SessionInfo("other","other","/test","","idle",0)) }
            } finally { release.countDown() }
            delay(100)
            assertEquals("other",state.value.selected!!.id);assertTrue(state.value.outgoing.isEmpty())
        }
    }
    @Test fun completedUserEventWithoutClientIdPreservesReconciliation() = runBlocking {
        fixture(OutgoingState.SENDING) { vm,state,_,_ ->
            withContext(Dispatchers.Main) {
                event(vm,obj("method" to "item/started","params" to obj("threadId" to "s","item" to formal())))
                val completed=formal();completed.remove("clientId")
                event(vm,obj("method" to "item/completed","params" to obj("threadId" to "s","item" to completed)))
            }
            until { state.value.outgoing.isEmpty() }
            assertEquals("command",state.value.items.single { it.id=="formal" }.clientId)
        }
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val result=mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) { if(n==null)return;if(n.isVisibleToUser)result+=n;for(i in 0 until n.childCount)walk(n.getChild(i)) }
        walk(inst.uiAutomation.rootInActiveWindow);return result
    }
    @Test fun screenshotStyleReplyRendersMarkupAndKeepsQuestionAboveAnswer(): Unit = runBlocking {
        val formal=TimelineItem("user","userMessage","测试问题",clientId="c")
        val receipt=OutgoingMessage("s","c","测试问题",OutgoingState.ACCEPTED,precedingItemIds=emptyList(),confirmedItem=formal)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme {
                ChatTimeline("Codex",listOf(TimelineItem("answer","agentMessage","已发布 **0.4.35 / 45**。\n\n- 提交：`fdff5132`\n- **未 push**")),listOf(receipt),emptyList(),
                    true,false,null,true,false,Modifier.fillMaxSize().safeDrawingPadding(),{},{},{_,_->})
            } } }
            until { nodes().any { it.text?.toString()=="已发布 0.4.35 / 45。" } }
            val all=nodes();assertFalse(all.any { it.text?.toString()?.contains("**")==true })
            assertFalse(all.any { it.text?.toString()=="已接收" })
            fun top(n:AccessibilityNodeInfo)=Rect().also { n.getBoundsInScreen(it) }.top
            assertTrue(all.filter { it.text?.toString()=="测试问题" }.maxOf(::top) < top(all.first { it.text?.toString()=="已发布 0.4.35 / 45。" }))
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(inst.targetContext.cacheDir,"receipt-markdown-review.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle()
            }
        }
    }
    @Test fun completionWhileBackgroundedDoesNotRestartReceiptReads() = runBlocking {
        fixture(OutgoingState.ACCEPTED) { vm,state,bridge,_ ->
            withContext(Dispatchers.Main) {
                vm.background()
                event(vm,obj("method" to "turn/completed","params" to obj("threadId" to "s","turn" to obj("id" to "turn","status" to "completed"))))
            }
            delay(100);assertTrue(bridge.unexpected.isEmpty())
            assertNull(state.value.outgoing.single().confirmedItem)
            bridge.scripted["thread/items/list"]={obj("data" to JSONArray().put(obj("item" to formal())))}
            withContext(Dispatchers.Main) { state.value=state.value.copy(foreground=true);invoke(vm,"recoverReceipts","s") }
            until { state.value.outgoing.single().confirmedItem != null }
        }
    }
    @Test fun fencedCodeAndTableRenderAsSelectableNativeContent(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { PocketHelmTheme {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    AgentParagraph(TimelineItem("answer","agentMessage", "# 检查结果\n\n```python\nprint(\"**literal**\")\n```\n\n| 项目 | 状态 |\n| --- | --- |\n| 回执 | **通过** |"), "Codex") {_,_->}
                }
            } } }
            until { nodes().any { it.text?.toString()=="复制代码" } && nodes().any { it.text?.toString()=="通过" } }
            assertTrue(nodes().any { it.text?.toString()?.contains("**literal**")==true })
            assertFalse(nodes().any { it.text?.toString()?.contains("| ---")==true })
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(inst.targetContext.cacheDir,"markdown-blocks-review.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle()
            }
        }
    }

    @Test fun failedLocalReconciliationStaysProtectedAndCanBeRetried() = runBlocking {
        fixture(OutgoingState.UNCERTAIN) { vm,state,bridge,vault ->
            bridge.scripted["thread/items/list"]={obj("data" to JSONArray().put(obj("item" to formal())))}
            val app=vm.getApplication<TestPrefsApp>()
            app.failCommits=true
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            awaitReceipt(vm)
            assertNotNull(state.value.uncertain);assertNull(state.value.outgoing.single().confirmedItem)
            assertNotNull(vault.get("pending:${state.value.profile.identity}:s"))
            app.failCommits=false
            withContext(Dispatchers.Main) { invoke(vm,"recoverReceipts","s") }
            until { state.value.uncertain==null && state.value.outgoing.single().confirmedItem!=null }
        }
    }

}
