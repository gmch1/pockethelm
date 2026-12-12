package com.gmch.codexremote

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run the two methods on opposite sides of a signed package upgrade. Synthetic data only. */
@RunWith(AndroidJUnit4::class)
class StoreUpgradeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
    private val namespace = "store_upgrade_46_47"
    private val app = TestPrefsApp(namespace).also { it.attach(context) }
    private val vault = Vault(app)
    private val profile = ConnectionProfile(useJump = false, host = "upgrade.invalid", user = "test",
        useDeviceKey = false, root = "/work")
    private val thread = SessionInfo("fixture", "[测试]升级", "/work", "", "idle", 1)
    private val draft = "draft:${profile.identity}:${thread.id}"
    private val pending = "pending:${profile.identity}:${thread.id}"

    @Test fun seedVersion46(): Unit = runBlocking {
        assumeTrue(version == "0.4.36")
        vault.put("profile", profile.json().toString())
        vault.put("ui:engine", "codex")
        vault.put(draft, "升级前草稿")
        vault.put(pending, obj("clientId" to "before-upgrade", "text" to "旧请求").toString())
        vault.put("dsh:$draft", "另一个引擎的草稿")
        vault.put("dsh:$pending", obj("commandId" to "dsh-before-upgrade", "text" to "未决").toString())
        ResumeCache(app, "codex").write(ResumeSnapshot(profile.resumeIdentity, selected = thread,
            sessions = listOf(thread), items = listOf(TimelineItem("item", "agentMessage", "升级前回答"))))
        assertEquals("升级前草稿", vault.get(draft))
        assertNull(vault.get("$draft:revision"))
    }

    @Test fun restoreVersion47WithoutReplay(): Unit = runBlocking {
        assumeTrue(version == "2.0.0" && vault.get(draft) != null)
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        val dsh = withContext(Dispatchers.Main) { DshViewModel(app) }
        try {
            val restored = withTimeout(10000) {
                vm.state.first { it.selected?.id == thread.id && !it.editorLoading && it.outgoing.isNotEmpty() }
            }
            assertEquals("升级前草稿", restored.draft)
            assertTrue(restored.draftRevision.isNotEmpty())
            assertEquals(restored.draftRevision, vault.get("$draft:revision"))
            assertEquals("升级前回答", restored.items.single().text)
            assertEquals("before-upgrade", restored.uncertain!!.getString("clientId"))
            assertEquals(OutgoingState.UNCERTAIN, restored.outgoing.single().state)
            assertFalse(restored.connected || restored.sending)
            withContext(Dispatchers.Main) { dsh.open(DshSessionRow(thread.id, thread.cwd)) }
            assertEquals("另一个引擎的草稿", dsh.state.value.draft)
            assertEquals("dsh-before-upgrade", dsh.state.value.outgoing.single().clientId)
            assertEquals(OutgoingState.UNCERTAIN, dsh.state.value.outgoing.single().state)
            assertFalse(dsh.state.value.connected || dsh.state.value.promptInFlight)
        } finally {
            withContext(Dispatchers.Main) { vm.viewModelScope.cancel(); dsh.viewModelScope.cancel() }
            app.noBackupFilesDir.deleteRecursively()
            context.deleteSharedPreferences("pockethelm_test_$namespace-vault")
        }
    }
}
