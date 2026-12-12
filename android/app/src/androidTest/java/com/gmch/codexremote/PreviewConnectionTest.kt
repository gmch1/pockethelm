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
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Opt-in preview-only connection test. The runner revokes the dedicated device ID afterwards. */
@RunWith(AndroidJUnit4::class)
class PreviewConnectionTest {
    @Test fun pairListReadAndReconnectWithoutStartingATurn(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ticket = File(context.filesDir, "preview-connection.ticket")
        assumeTrue(context.packageName == "com.gmch.codexremote.preview" && ticket.exists())
        val app = TestPrefsApp(UUID.randomUUID().toString()).apply { attach(context) }
        val store = Vault(app)
        val vm = withContext(Dispatchers.Main) { RemoteViewModel(app) }
        try {
            val identity = DeviceIdentity.generate()
            store.put(DeviceIdentity.SLOT, identity.json())
            val key = Base64.getDecoder().decode(identity.publicKey.split(' ')[1])
            val id = MessageDigest.getInstance("SHA-256").digest(key).take(12).joinToString("") { "%02x".format(it) }
            File(context.filesDir, "preview-connection.id").writeText(id)
            val raw = ticket.readText().trim()
            ticket.delete()
            withContext(Dispatchers.Main) { vm.foreground(); vm.pair(raw) }.join()
            withTimeout(90000) { vm.state.first { it.connected && !it.busy && it.sessions.isNotEmpty() } }
            val first = vm.state.value.sessions.first()
            val api = withContext(Dispatchers.Main) { vm.sessionClient() }
            val ref = api.session(first.id)
            val items = api.history(ref)
            assertEquals(first.id, items.session.nativeId)
            assertTrue(items.items.size <= 80)
            withContext(Dispatchers.Main) { vm.disconnect(); vm.connect() }
            withTimeout(90000) { vm.state.first { it.connected && !it.busy && it.recoveryPhase == RecoveryPhase.Ready } }
            assertTrue(vm.state.value.sessions.isNotEmpty())
            assertFalse(vm.state.value.sending)
            assertTrue(vm.state.value.outgoing.isEmpty())
            withContext(Dispatchers.Main) { vm.disconnect() }
            val dsh = withContext(Dispatchers.Main) { DshViewModel(app).also { it.enter() } }
            try {
                withTimeout(90000) {
                    dsh.state.first { state ->
                        check(state.error == null) { "dsh handshake failed" }
                        state.connected && state.sessionsFresh
                    }
                }
                assertFalse(dsh.state.value.promptInFlight)
                assertTrue(dsh.state.value.outgoing.isEmpty())
            } finally {
                withContext(Dispatchers.Main) {
                    dsh.disconnectManually()
                    dsh.viewModelScope.cancel()
                }
            }
        } finally {
            ticket.delete()
            withContext(Dispatchers.Main) { vm.disconnect(); vm.viewModelScope.cancel() }
            context.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.noBackupFilesDir.deleteRecursively()
        }
    }
}
