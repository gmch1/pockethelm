package com.gmch.codexremote

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentLinkedQueue

/** R4–R6: real ViewModels and RPC framing; no system network changes or model calls. */
@RunWith(AndroidJUnit4::class)
class RecoveryLifecycleTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    @Suppress("UNCHECKED_CAST")
    private fun <T> state(vm: Any) = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun app() = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
    private fun clear(app: TestPrefsApp) { inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault"); app.prefsContext.noBackupFilesDir.deleteRecursively() }
    private suspend fun await(test: () -> Boolean) = withTimeout(5_000) { while (!test()) delay(10) }
    private suspend fun fence(vm: Any) {
        val rpc = vm.javaClass.getDeclaredField("rpc").apply { isAccessible = true }.get(vm) as RpcClient
        rpc.call("fence", obj(), timeout = 3000)
    }
    private suspend fun codexResume(existing: Boolean, tabSwitch: Boolean) {
        val app = app(); lateinit var vm: RemoteViewModel
        inst.runOnMainSync { vm = RemoteViewModel(app) }
        val state = state<UiState>(vm); state.value = UiState(saved = true, connected = true, foreground = true)
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val reads = AtomicInteger()
        val bridge = FakeRpcBridge(vm)
        val blockedRead = if (existing) 2 else 1
        bridge.scripted["thread/read"] = {
            if (reads.incrementAndGet() == blockedRead) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            obj("thread" to obj("id" to "A", "cwd" to "/tmp/test", "status" to obj("type" to "notLoaded")))
        }
        bridge.scripted["thread/turns/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["thread/items/list"] = { obj("data" to JSONArray().put(obj("item" to obj("id" to "message-A", "type" to "agentMessage", "text" to "existing content")))) }
        bridge.scripted["fence"] = { obj() }; bridge.install()
        try {
            inst.runOnMainSync { vm.openThread(SessionInfo("A", "A", "/tmp/test", "", "idle", 0)) }
            if (existing) {
                await { state.value.recoveryPhase == RecoveryPhase.Ready }
                inst.runOnMainSync { vm.retryHistory() }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            inst.runOnMainSync { vm.draft("preserved draft"); if (tabSwitch) vm.leave() else vm.background(); vm.foreground() }
            release.countDown()
            await { state.value.recoveryPhase == RecoveryPhase.Ready }
            fence(vm)
            assertEquals(blockedRead + 1, reads.get())
            assertEquals("existing content", state.value.items.single().text)
            assertEquals("preserved draft", state.value.draft)
            assertFalse(state.value.historyLoading); assertNull(state.value.historyError)
            // A completed, fresh target must still dedupe a subsequent short visit.
            inst.runOnMainSync { vm.background(); vm.foreground() }
            fence(vm)
            assertEquals(blockedRead + 1, reads.get())
            assertEquals(RecoveryPhase.Ready, state.value.recoveryPhase)
        } finally {
            release.countDown(); inst.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
            bridge.close(); bridge.assertClean(); clear(app)
        }
    }
    @Test fun codexQuickReturnRestartsFirstRead(): Unit = runBlocking { codexResume(false, false) }
    @Test fun codexTabReturnRestartsInterruptedRefreshAndPreservesContent(): Unit = runBlocking { codexResume(true, true) }

    @Test fun codexPausedGlobalReadsResumeWithoutReloadingFreshHistory(): Unit = runBlocking {
        for (models in listOf(true, false)) {
            val app = app(); lateinit var vm: RemoteViewModel
            inst.runOnMainSync { vm = RemoteViewModel(app) }
            val state = state<UiState>(vm)
            state.value = UiState(saved = true, connected = true, foreground = true, recoveryPhase = RecoveryPhase.Ready,
                selected = SessionInfo("A", "A", "/tmp/test", "", "idle", 0))
            val entered = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
            val bridge = FakeRpcBridge(vm)
            bridge.scripted[if (models) "model/list" else "account/rateLimits/read"] = {
                if (calls.incrementAndGet() == 1) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                if (models) obj("data" to JSONArray().put(obj("id" to "model-X"))) else obj()
            }
            bridge.install()
            try {
                inst.runOnMainSync { if (models) vm.refreshModels() else vm.refreshQuota() }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                inst.runOnMainSync { vm.background(); vm.foreground() }
                release.countDown()
                await { if (models) state.value.models.isNotEmpty() else state.value.quota != null }
                assertEquals(2, calls.get())
                assertEquals(RecoveryPhase.Ready, state.value.recoveryPhase)
                assertFalse(state.value.modelsLoading || state.value.quotaLoading)
            } finally {
                release.countDown(); inst.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
                bridge.close(); bridge.assertClean(); clear(app)
            }
        }
    }

    @Test fun codexPausedStatusEnrichmentResumesWithoutReloadingList(): Unit = runBlocking {
        val app = app(); lateinit var vm: RemoteViewModel
        inst.runOnMainSync { vm = RemoteViewModel(app) }
        val state = state<UiState>(vm); state.value = UiState(saved = true, connected = true, foreground = true, projects = listOf("/tmp"))
        RemoteViewModel::class.java.getDeclaredField("projectsSyncedAt").apply { isAccessible = true }.setLong(vm, System.currentTimeMillis())
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val lists = AtomicInteger(); val statuses = AtomicInteger()
        val bridge = FakeRpcBridge(vm)
        bridge.scripted["thread/list"] = {
            lists.incrementAndGet()
            obj("data" to JSONArray().put(obj("id" to "A", "cwd" to "/tmp", "status" to obj("type" to "idle"))))
        }
        bridge.scripted["thread/turns/list"] = {
            if (statuses.incrementAndGet() == 1) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            obj("data" to JSONArray().put(obj("id" to "turn-A", "status" to "completed")))
        }
        bridge.scripted["model/list"] = { obj("data" to JSONArray()) }
        bridge.scripted["account/rateLimits/read"] = { obj() }
        bridge.scripted["fs/readDirectory"] = { obj("entries" to JSONArray()) }
        bridge.scripted["fence"] = { obj() }; bridge.install()
        try {
            inst.runOnMainSync { vm.refresh() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            await { state.value.recoveryPhase == RecoveryPhase.Ready }
            inst.runOnMainSync { vm.background(); vm.foreground() }
            release.countDown()
            await { state.value.sessions.singleOrNull()?.lastTurnStatus == "completed" }
            fence(vm)
            assertEquals(2, statuses.get()); assertEquals(1, lists.get())
        } finally {
            release.countDown(); inst.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
            bridge.close(); bridge.assertClean(); clear(app)
        }
    }

}
