package com.gmch.codexremote

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gmch.codexremote.app.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class EngineBoundaryTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    @Test fun environmentStorePreservesFormatsAndSessionRecordsAndDoesNotPersistPassphrases(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vault = Vault(fixture)
        val profile = ConnectionProfile(name = "fixture", useJump = false, host = "127.0.0.1", user = "test", root = "/tmp", useDeviceKey = false)
        vault.put("draft:fixture", "keep draft"); vault.put("pending:fixture", "keep pending")
        val store = EnvironmentStore.forApp(fixture)
        store.save(profile, "ephemeral-target", "ephemeral-jump")
        assertEquals(profile, ConnectionProfile.from(org.json.JSONObject(vault.get("profile")!!)))
        assertEquals("keep draft", vault.get("draft:fixture")); assertEquals("keep pending", vault.get("pending:fixture"))
        assertEquals("ephemeral-target", store.targetPassphrase)
        store.clearPassphrases(); assertEquals("", store.targetPassphrase); assertEquals("", store.jumpPassphrase)
        val rawPrefs = fixture.getSharedPreferences("vault", 0).all
        assertEquals(setOf("profile", "draft:fixture", "pending:fixture"), rawPrefs.keys)
        assertFalse(rawPrefs.keys.any { vault.get(it)?.contains("ephemeral-") == true })
        inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
    }
    @Test fun staleOrChangedHostChallengesCannotBeTrusted(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        lateinit var app: AppViewModel
        inst.runOnMainSync {
            app = AppViewModel(fixture)
            val vm = RemoteViewModel(fixture)
            app.bind(vm)
            @Suppress("UNCHECKED_CAST")
            val state = RemoteViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
            val challenge = HostChallenge("fixture", "ssh-ed25519", "public-key", "fingerprint", false)
            val revision = vm.environmentRevision
            app.trustHost(challenge, revision)
            assertNull(app.store.vault.get("host:fixture"))
            state.value = state.value.copy(challenge = challenge)
            app.trustHost(challenge, revision + 1)
            assertNull(app.store.vault.get("host:fixture"))
            val changed = challenge.copy(changed = true)
            state.value = state.value.copy(challenge = changed)
            app.trustHost(changed, revision)
            assertNull(app.store.vault.get("host:fixture"))
            state.value = state.value.copy(challenge = challenge)
            app.trustHost(challenge, revision)
            assertEquals("public-key", app.store.vault.get("host:fixture"))
            vm.viewModelScope.cancel()
            app.viewModelScope.cancel()
        }
        inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
    }
    @Test fun pairingCommitsOnlyAfterVerificationAndLeavesDraftsIntact(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store = EnvironmentStore.forApp(fixture)
        store.vault.put("draft:fixture", "keep")
        val pin = DeviceIdentity.generate().publicKey.split(' ')[1]
        val ticket = PairingTicket.PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(obj(
            "v" to 2, "expires" to System.currentTimeMillis() / 1000 + 120,
            "host" to "127.0.0.1", "port" to 22, "user" to "fixture", "hostKey" to pin,
            "key" to "-----BEGIN OPENSSH PRIVATE KEY-----${"x".repeat(300)}").toString().toByteArray())
        val profile = ConnectionProfile(name = "verified fixture", jumpHost = "127.0.0.1", jumpUser = "device",
            host = "127.0.0.1", user = "test", root = "/tmp", environmentId = "fixture", configVersion = 2)
        var reject = true; var changes = 0
        val controller = EnvironmentController(fixture, scope, store,
            EnvironmentVerifier { _, _ ->
                assertNull(store.vault.get("profile")); assertNull(store.vault.get("host:fixture"))
                if (reject) throw java.io.IOException("verification failed")
            }, beforeChange = {}, changed = { changes++ },
            exchange = { _, publicKey -> assertTrue(publicKey.isNotBlank()); PairingGrant(profile, mapOf("host:fixture" to pin)) })
        try {
            withContext(Dispatchers.Main) { controller.pair(ticket) }.join()
            assertNull(store.vault.get("profile")); assertNull(store.vault.get("host:fixture"))
            assertEquals(0, changes); assertFalse(controller.state.value.busy)
            reject = false
            withContext(Dispatchers.Main) { controller.pair(ticket) }.join()
            assertEquals(profile, store.refresh().profile)
            assertEquals(pin, store.vault.get("host:fixture")); assertEquals("keep", store.vault.get("draft:fixture"))
            assertEquals(1, changes); assertEquals(1, controller.state.value.pairingCompleted)
            assertFalse(controller.state.value.busy); assertNull(controller.state.value.error)
        } finally { scope.cancel(); inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault") }
    }

    @Test fun clearingApplicationOwnerClearsSharedEphemeralPassphrases(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val owner = object : androidx.lifecycle.ViewModelStoreOwner {
            override val viewModelStore = androidx.lifecycle.ViewModelStore()
        }
        inst.runOnMainSync {
            val app = androidx.lifecycle.ViewModelProvider(owner, androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory(fixture))[AppViewModel::class.java]
            app.store.save(ConnectionProfile(useJump = false, host = "127.0.0.1", user = "fixture", root = "/tmp", useDeviceKey = false), "target-secret", "jump-secret")
            owner.viewModelStore.clear()
            // Keep the old store strongly reachable: this must not rely on GC/WeakReference expiry.
            assertEquals("", app.store.targetPassphrase); assertEquals("", app.store.jumpPassphrase)
        }
        inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
    }

    @Test fun changingEnvironmentCancelsOldCodexAction(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        lateinit var vm: RemoteViewModel
        inst.runOnMainSync { vm = RemoteViewModel(fixture) }
        @Suppress("UNCHECKED_CAST")
        val state = RemoteViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<UiState>
        state.value = UiState(connected = true, selected = SessionInfo("A", "A", "/tmp", "", "active", 0, activeTurnId = "turn-A"))
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val bridge = FakeRpcBridge(vm)
        bridge.scripted["turn/interrupt"] = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); obj() }
        bridge.install()
        lateinit var action: Job
        try {
            inst.runOnMainSync { action = vm.interrupt() }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                vm.environmentChanging()
                EnvironmentStore.forApp(fixture).save(ConnectionProfile(useJump = false, host = "127.0.0.1", user = "other", root = "/tmp", useDeviceKey = false), "", "")
                vm.reloadEnvironment()
            }
            withTimeout(3000) { action.join() }; release.countDown()
            assertTrue(action.isCancelled); assertNull(state.value.selected); assertNull(state.value.error)
        } finally {
            release.countDown(); inst.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
            bridge.close(); bridge.assertClean()
            inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
            fixture.prefsContext.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun unreadableEnvironmentDoesNotLoseForegroundLifecycleState(): Unit = runBlocking {
        val fixture = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        Vault(fixture).put("profile", "not valid json")
        lateinit var vm: RemoteViewModel
        inst.runOnMainSync {
            vm = RemoteViewModel(fixture)
            vm.foreground()
            assertTrue(vm.state.value.foreground)
            assertFalse(vm.state.value.connected)
            assertNotNull(vm.state.value.error)
            EnvironmentStore.forApp(fixture).save(ConnectionProfile(useJump = false, host = "127.0.0.1", user = "fixture", root = "/tmp", useDeviceKey = false), "", "")
            assertTrue(vm.reloadEnvironment())
            assertTrue(vm.state.value.foreground); assertTrue(vm.state.value.saved)
            vm.disconnect(); vm.viewModelScope.cancel()
        }
        inst.targetContext.deleteSharedPreferences("pockethelm_test_${fixture.namespace}-vault")
        fixture.prefsContext.noBackupFilesDir.deleteRecursively()
    }

}
