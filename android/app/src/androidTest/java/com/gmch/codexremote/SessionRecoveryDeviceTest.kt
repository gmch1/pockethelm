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
import java.io.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The server keeps accepting requests while A's response is withheld. This tests
 * request ownership, not a real engine's ability to execute RPCs concurrently. */
@RunWith(AndroidJUnit4::class)
class SessionRecoveryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private class Bridge(val vm: Any) : Closeable {
        val enteredA = CountDownLatch(1)
        val interrupts = java.util.concurrent.atomic.AtomicInteger()
        private val held = AtomicReference<JSONObject?>()
        private val input = PipedInputStream()
        private val output = PipedOutputStream(input)
        private val serverInput = PipedInputStream()
        private val clientOutput = PipedOutputStream(serverInput)
        val rpc = RpcClient(input, clientOutput, {}, {})
        private fun result(request: JSONObject): JSONObject {
            val p = request.getJSONObject("params")
            val id = p.string("threadId")
            return when (request.string("method")) {
                "turn/interrupt" -> { interrupts.incrementAndGet(); obj() }
                "thread/read" -> obj("thread" to obj("id" to id, "name" to "会话$id", "cwd" to "/tmp/recovery",
                    "status" to obj("type" to "notLoaded")))
                else -> obj("data" to JSONArray())
            }
        }
        private fun respond(r: JSONObject) = synchronized(output) {
            output.write((obj("id" to r.get("id"), "result" to result(r)).toString() + "\n").toByteArray())
            output.flush()
        }
        private val worker = thread(name = "recovery-test-server") {
            try {
                serverInput.bufferedReader().useLines { lines -> lines.forEach { line ->
                    val r = JSONObject(line)
                    val p = r.getJSONObject("params")
                    if (r.string("method") == "thread/read" && p.string("threadId") == "A") {
                        held.set(r); enteredA.countDown()
                    } else respond(r)
                } }
            } catch (_: IOException) { }
        }
        init { vm.javaClass.getDeclaredField("rpc").apply { isAccessible = true }.set(vm, rpc) }
        fun releaseA() { held.getAndSet(null)?.let(::respond) }
        override fun close() {
            rpc.close(); clientOutput.close(); output.close(); input.close(); serverInput.close()
            worker.join(2_000); check(!worker.isAlive)
        }
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> state(vm: Any) = vm.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    @Test fun codexSwitchesWhileOldResponseIsMissingAndIgnoresItWhenItArrives() = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var vm: RemoteViewModel
        instrumentation.runOnMainSync { vm = RemoteViewModel(app) }
        val flow = state<UiState>(vm)
        flow.value = UiState(connected = true)
        try {
            Bridge(vm).use { server ->
                fun open(id: String) = instrumentation.runOnMainSync {
                    vm.openThread(SessionInfo(id, id, "/tmp/recovery", "", "idle", 0))
                }
                open("A")
                assertTrue(server.enteredA.await(5, TimeUnit.SECONDS))
                lateinit var interrupt: Job
                instrumentation.runOnMainSync {
                    flow.value = flow.value.copy(selected = flow.value.selected!!.copy(runtime = "active", activeTurnId = "turn-A"))
                    interrupt = vm.interrupt()
                }
                withTimeout(2_000) { interrupt.join() }
                assertEquals("history read must not hold the control-action lock", 1, server.interrupts.get())
                open("B")
                withTimeout(5_000) { while (flow.value.recoveryPhase != RecoveryPhase.Ready) delay(10) }
                assertEquals("B", flow.value.selected?.id)
                assertFalse(flow.value.busy)
                server.releaseA()
                server.rpc.call("fence", obj(), timeout = 2_000)
                assertEquals("B", flow.value.selected?.id)
                assertNull(flow.value.historyError)
            }
        } finally {
            instrumentation.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() }
            instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
            app.prefsContext.noBackupFilesDir.deleteRecursively()
        }
    }

    @Test fun explicitDisconnectDoesNotReconnectOnForeground(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var c: RemoteViewModel
        lateinit var d: DshViewModel
        instrumentation.runOnMainSync {
            c = RemoteViewModel(app); d = DshViewModel(app)
            state<UiState>(c).value = UiState(saved = true, connected = true)
            state<DshState>(d).value = DshState(connected = true)
            DshViewModel::class.java.getDeclaredField("active").apply { isAccessible = true }.set(d, true)
            c.disconnectManually(); d.disconnectManually()
            c.foreground(); d.foreground()
            assertFalse(c.state.value.connected); assertFalse(d.state.value.connected)
            assertNull(RemoteViewModel::class.java.getDeclaredField("connectionJob").apply { isAccessible = true }.get(c))
            assertNull(DshViewModel::class.java.getDeclaredField("job").apply { isAccessible = true }.get(d))
            c.viewModelScope.cancel(); d.viewModelScope.cancel()
        }
        instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        app.prefsContext.noBackupFilesDir.deleteRecursively()
    }

    @Test fun detailTimeoutFinishesWithoutErrorOnNextSuccessfulRecovery(): Unit = runBlocking {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(instrumentation.targetContext) }
        lateinit var vm: RemoteViewModel
        instrumentation.runOnMainSync { vm = RemoteViewModel(app); vm.recovery.detailBudgetMs = 120 }
        val state = state<UiState>(vm); state.value = UiState(connected = true)
        Bridge(vm).use {
            try {
                instrumentation.runOnMainSync { vm.openThread(SessionInfo("A", "A", "/tmp/recovery", "", "idle", 0)) }
                withTimeout(5_000) { while (state.value.recoveryPhase != RecoveryPhase.Failed) delay(10) }
                assertFalse(state.value.historyLoading)
                assertFalse(state.value.busy)
                instrumentation.runOnMainSync { vm.openThread(SessionInfo("B", "B", "/tmp/recovery", "", "idle", 0)) }
                withTimeout(5_000) { while (state.value.recoveryPhase != RecoveryPhase.Ready) delay(10) }
                assertNull(state.value.historyError); assertNull(state.value.error)
            } finally { instrumentation.runOnMainSync { vm.disconnect(); vm.viewModelScope.cancel() } }
        }
        instrumentation.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        app.prefsContext.noBackupFilesDir.deleteRecursively()
    }
}
