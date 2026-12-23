package com.gmch.codexremote

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only connection and session-list check for Codex. */
@RunWith(AndroidJUnit4::class)
class EngineSmokeDeviceTest {
    @Test fun codexConnectsAndLists() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as android.app.Application
        assumeTrue("Paired device profile is not installed", Vault(app).get("profile") != null)
        lateinit var vm: RemoteViewModel
        instrumentation.runOnMainSync { vm = RemoteViewModel(app); vm.foreground() }
        try {
            withTimeout(120_000) {
                while (!(vm.state.value.connected && vm.state.value.sessions.isNotEmpty())) {
                    vm.state.value.error?.let { error(it) }; delay(100)
                }
            }
            instrumentation.runOnMainSync { vm.refresh() }
            withTimeout(60_000) { while (vm.state.value.busy) delay(100) }
            assertTrue(vm.state.value.connected)
        } finally { instrumentation.runOnMainSync { vm.disconnectManually() } }
    }
}
