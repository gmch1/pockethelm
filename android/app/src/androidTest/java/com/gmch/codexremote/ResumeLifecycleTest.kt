package com.gmch.codexremote

import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ResumeLifecycleTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = TestPrefsApp(UUID.randomUUID().toString()).apply { attach(instrument.targetContext) }
    private val models = mutableListOf<AndroidViewModel>()
    private val bridges = mutableListOf<FakeRpcBridge>()
    private val profile = ConnectionProfile(useJump = false, host = "example.invalid", user = "test", root = "/work",
        useDeviceKey = true, configVersion = 2, environmentId = "test-${app.namespace}")
    private fun main(block: () -> Unit) = instrument.runOnMainSync(block)
    private fun field(vm: Any, name: String) = vm.javaClass.getDeclaredField(name).apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST") private fun <T> state(vm: Any) = field(vm, "mutable").get(vm) as MutableStateFlow<T>
    private fun codex(): RemoteViewModel { lateinit var vm: RemoteViewModel; main { vm = RemoteViewModel(app); models += vm }; return vm }
    private fun dsh(): DshViewModel { lateinit var vm: DshViewModel; main { vm = DshViewModel(app); models += vm }; return vm }
    private suspend fun await(test: () -> Boolean) = withTimeout(8_000) { while (!test()) delay(20) }
    private fun seedProfile() { Vault(app).put("profile", profile.json().toString()) }
    private suspend fun restored(vm: Any) { (field(vm, "restoreJob").get(vm) as Job).join() }

    @Test fun encryptedCacheRejectsCorruptionOtherEnvironmentAndOtherEngine() = runBlocking {
        val cache = ResumeCache(app, "codex")
        cache.write(ResumeSnapshot(profile.resumeIdentity, items = listOf(TimelineItem("i", "agentMessage", "PRIVATE-CACHED-ANSWER"))))
        val file = File(app.noBackupFilesDir, "resume-v1-codex.bin")
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("PRIVATE-CACHED-ANSWER"))
        assertEquals("PRIVATE-CACHED-ANSWER", cache.read(profile.resumeIdentity)!!.items.single().text)
        assertNull(cache.read("other-environment"))
        assertNull(ResumeCache(app, "dsh").read(profile.resumeIdentity))
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(cache.read(profile.resumeIdentity))
    }

    @Test fun coldCodexRestoresPageHistoryDraftAndPendingWithoutSending() = runBlocking {
        seedProfile(); val vault = Vault(app)
        vault.put("draft:${profile.identity}:s", "尚未发送的草稿")
        vault.put("pending:${profile.identity}:s", obj("clientId" to "pending-id", "text" to "待核对").toString())
        val session = SessionInfo("s", "缓存会话", "/work", "", "active", 1)
        ResumeCache(app, "codex").write(ResumeSnapshot(profile.resumeIdentity, 1, listOf(session), listOf("/work"), session,
            listOf(TimelineItem("i", "agentMessage", "缓存回答"))))
        val vm = codex(); restored(vm)
        val s = vm.state.value
        assertEquals(1, s.tab)
        assertEquals("s", s.selected!!.id); assertEquals("缓存回答", s.items.single().text)
        assertEquals("尚未发送的草稿", s.draft); assertNotNull(s.uncertain)
        assertEquals(OutgoingState.UNCERTAIN, s.outgoing.single().state)
        assertTrue(s.historyCached); assertTrue(s.sessionsCached); assertFalse(s.connected)
        assertNull(field(vm, "rpc").get(vm)); assertFalse(s.historyLoading)
    }

    @Test fun quickCodexReturnReusesConnectionWithoutReloading() = runBlocking {
        val vm = codex(); restored(vm)
        val flow = state<UiState>(vm)
        main { flow.value = UiState(profile = profile, saved = true, connected = true, foreground = true, recoveryPhase = RecoveryPhase.Ready,
            items = listOf(TimelineItem("i", "agentMessage", "保留内容"))) }
        val bridge = FakeRpcBridge(vm).also { it.install(); bridges += it }
        val rpc = field(vm, "rpc").get(vm)
        main { vm.background(); vm.foreground() }
        delay(100)
        assertSame(rpc, field(vm, "rpc").get(vm)); assertTrue(vm.state.value.connected)
        assertEquals("保留内容", vm.state.value.items.single().text)
        assertTrue(bridge.unexpected.isEmpty())
    }

    @Test fun longBackgroundReleasesBothChannels() = runBlocking {
        val c = codex(); val d = dsh(); restored(c)
        main {
            state<UiState>(c).value = UiState(connected = true, foreground = true)
            state<DshState>(d).value = DshState(connected = true)
            field(d, "visible").set(d, true)
        }
        bridges += FakeRpcBridge(c).also { it.install() }; bridges += FakeRpcBridge(d).also { it.install() }
        main { c.background(); d.background() }
        assertTrue(c.state.value.connected); assertTrue(d.state.value.connected)
        withTimeout(BACKGROUND_GRACE_MS + 5_000) {
            while (c.state.value.connected || d.state.value.connected) delay(100)
        }
        assertNull(field(c, "rpc").get(c)); assertNull(field(d, "rpc").get(d))
    }

    @Test fun codexListAppearsBeforeSlowStatusEnrichment() = runBlocking {
        val vm = codex(); restored(vm)
        val flow = state<UiState>(vm)
        main { flow.value = UiState(connected = true, cursor = "next") }
        val gate = CountDownLatch(1); val entered = CountDownLatch(1)
        val bridge = FakeRpcBridge(vm).also { it.install(); bridges += it }
        bridge.scripted["thread/list"] = { obj("data" to JSONArray().put(obj("id" to "s", "name" to "立即展示", "updatedAt" to 1))) }
        bridge.scripted["thread/turns/list"] = { entered.countDown(); gate.await(5, TimeUnit.SECONDS); obj("data" to JSONArray().put(obj("status" to "completed"))) }
        try {
            main { vm.moreSessions() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals("立即展示", vm.state.value.sessions.single().title)
            assertFalse(vm.state.value.busy)
        } finally { gate.countDown() }
        await { vm.state.value.sessions.single().lastTurnStatus == "completed" }
    }

    @Test fun changingTabsKeepsBothChannelsPastBackgroundTimeout() = runBlocking {
        seedProfile(); val c = codex(); val d = dsh(); restored(c)
        main {
            state<UiState>(c).value = UiState(profile = profile, saved = true, connected = true, foreground = true)
            state<DshState>(d).value = DshState(connected = true, sessionsFresh = true, recoveryPhase = RecoveryPhase.Ready,
                sessions = listOf(DshSessionRow("d", "/work")))
            field(d, "active").set(d, true); field(d, "visible").set(d, true)
        }
        val cb = FakeRpcBridge(c).also { it.install(); bridges += it }
        val db = FakeRpcBridge(d).also { it.install(); bridges += it }
        val crpc = field(c, "rpc").get(c); val drpc = field(d, "rpc").get(d)
        main { c.leave(); d.leave() }
        delay(BACKGROUND_GRACE_MS + 500)
        assertTrue(c.state.value.connected); assertTrue(d.state.value.connected)
        assertSame(crpc, field(c, "rpc").get(c)); assertSame(drpc, field(d, "rpc").get(d))
        assertEquals("d", d.state.value.sessions.single().id)
        assertTrue(cb.unexpected.isEmpty()); assertTrue(db.unexpected.isEmpty())
    }

    @After fun cleanup() {
        main { models.forEach { it.viewModelScope.cancel() } }
        bridges.forEach { it.close(); it.assertClean() }
        app.noBackupFilesDir.deleteRecursively()
        instrument.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
    }
}
