package com.gmch.codexremote

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in dsh engine device test (P3 gate): drives the real paired connection through
 * DshViewModel — connect, flat list, a [测试] session in the fixed test directory, one
 * real cheapest-tier turn, local queueing, $/cancel_request interruption, config
 * switching, close-on-back reappearing in the list, and D10 transcript retention.
 * Cleanup is honest: dsh has no session deletion, so the [测试] session stays on disk.
 */
@RunWith(AndroidJUnit4::class)
class DshDeviceIntegrationTest {
    companion object {
        // Prepared on the dev machine before the run; the task doc's fixed test directory.
        const val TEST_CWD = "/tmp/pockethelm-dsh-p3"
    }

    @Test fun pairedDshFullFlow(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as android.app.Application
        val vault = Vault(app)
        assumeTrue("Paired device profile is not installed", vault.get("profile") != null)
        lateinit var vm: DshViewModel
        fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun snapshot(s: DshState) = "conn=${s.connected} busy=${s.busy} sel=${s.selected?.id?.take(8)} " +
            "items=${s.items.size} out=[${s.outgoing.joinToString { "${it.state}:${it.receipt.ifBlank { "-" }}" }}] " +
            "queue=${s.queue.size} inFlight=${s.promptInFlight} sending=${s.sending} cfg=${s.config.size} fresh=${s.sessionsFresh}"
        // Each wait names its step; a timeout surfaces the full state snapshot.
        suspend fun awaitState(step: String, test: (DshState) -> Boolean) {
            try {
                withTimeout(120_000) {
                    while (!test(vm.state.value)) {
                        vm.state.value.error?.let { error("$step: $it") }
                        delay(100)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                error("$step timed out; state: ${snapshot(vm.state.value)}")
            }
        }
        onMain { vm = DshViewModel(app); vm.enter() }
        try {
            // Connect + flat list; rows carry no time (the engine has none).
            awaitState("connect+list") { it.connected && !it.busy && it.sessionsFresh }
            assertTrue(vm.state.value.agentVersion.isNotBlank())
            onMain { vm.create(TEST_CWD) }
            awaitState("create") { !it.busy && it.selected?.cwd == TEST_CWD && it.config.isNotEmpty() }
            val created = DshSessionRow(vm.state.value.selected!!.id, TEST_CWD)
            // Cost guard: the deployment default must stay the verified cheapest tier.
            val model = vm.state.value.config.first { it.id == "model" }
            assertTrue("model not the flash tier: ${model.currentValue}", model.currentValue.contains("flash", true))
            // One real turn with live output.
            onMain { vm.draft("回复 POCKETHELM_DSH_OK"); vm.send() }
            awaitState("turn1-accepted") { !it.sending && it.outgoing.any { row -> row.state == OutgoingState.ACCEPTED } }
            awaitState("turn1-output") { it.items.any { row -> row.kind == "agentMessage" && row.text.contains("POCKETHELM_DSH_OK") } }
            // Queue a message behind a long turn, then interrupt it ($/cancel_request on the wire).
            onMain { vm.draft("从一数到十，每数一个停顿一秒"); vm.send() }
            awaitState("turn2-inflight") { it.promptInFlight }
            onMain { vm.draft("回复 ok"); vm.send() }
            awaitState("queued-bubble") { it.queue.isNotEmpty() && it.outgoing.any { row -> row.state == OutgoingState.QUEUED } }
            onMain { vm.stop() }
            awaitState("interrupted") { it.outgoing.any { row -> row.receipt == "已中断" } }
            // A cancelled turn pauses the queue; explicit 立即发送 resumes the head.
            onMain { vm.promoteQueued(vm.state.value.queue.first()) }
            awaitState("resumed-complete") { !it.busy && it.outgoing.any { row -> row.state == OutgoingState.ACCEPTED && row.receipt == "已完成" && row.text == "回复 ok" } }
            // Config switching is per-session and reflects the server state.
            onMain { vm.setConfig("reasoning_effort", "high") }
            awaitState("effort-high") { !it.configBusy && it.config.first { c -> c.id == "reasoning_effort" }.currentValue == "high" }
            onMain { vm.setConfig("reasoning_effort", "") }
            awaitState("effort-default") { !it.configBusy && it.config.first { c -> c.id == "reasoning_effort" }.currentValue.isEmpty() }
            // close-on-back: the session reappears in the list and the transcript survives.
            onMain { vm.back() }
            awaitState("back") { it.selected == null }
            awaitState("relisted") { it.sessionsFresh && it.sessions.any { row -> row.id == created.id } }
            onMain { vm.open(vm.state.value.sessions.first { row -> row.id == created.id }) }
            awaitState("reopen") { it.selected?.id == created.id && it.config.isNotEmpty() && it.historyHint }
            assertTrue("transcript lost after back+reopen (D10)",
                vm.state.value.items.any { row -> row.kind == "agentMessage" && row.text.contains("POCKETHELM_DSH_OK") } )
            // Honest cleanup boundary: unload only; the [测试] session stays on disk.
            onMain { vm.back() }
            awaitState("final-back") { it.selected == null }
        } finally { onMain { vm.leave() } }
    }
}

/** Minimal G3 regression: the shared transport changes must leave Codex and ZCode connecting. */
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

    @Test fun zcodeConnectsAndLists() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as android.app.Application
        assumeTrue("Paired device profile is not installed", Vault(app).get("profile") != null)
        lateinit var vm: ZcodeViewModel
        instrumentation.runOnMainSync { vm = ZcodeViewModel(app); vm.enter() }
        try {
            withTimeout(120_000) {
                while (!(vm.state.value.connected && vm.state.value.providers.isNotEmpty())) {
                    vm.state.value.error?.let { error(it) }; delay(100)
                }
            }
            instrumentation.runOnMainSync { vm.refresh() }
            withTimeout(60_000) { while (vm.state.value.busy) delay(100) }
            assertTrue(vm.state.value.connected)
        } finally { instrumentation.runOnMainSync { vm.leave() } }
    }
}
