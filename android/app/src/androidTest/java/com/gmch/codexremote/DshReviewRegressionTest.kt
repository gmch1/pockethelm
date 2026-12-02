package com.gmch.codexremote

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gmch.codexremote.engines.dsh.*
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.coroutines.Continuation

/** Regression coverage for review R1-R5, using isolated storage and synthetic RPCs. */
@RunWith(AndroidJUnit4::class)
class DshReviewRegressionTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun field(vm: DshViewModel, name: String) = vm.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private val profile = ConnectionProfile(useJump = false, host = "review.invalid", user = "test", root = "/review", useDeviceKey = false)
    private val origin = EngineOrigin("review", "dsh", "one")
    @Suppress("UNCHECKED_CAST") private fun state(vm: DshViewModel) = field(vm,"mutable").get(vm) as MutableStateFlow<DshState>
    private fun pending(id: String) = "dsh:pending:${profile.identity}:$id"
    private fun select(vm: DshViewModel, id: String) = vm.javaClass.getDeclaredMethod("select", DshOpenSession::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(vm,DshOpenSession(id,"/review"),true)
    private suspend fun fixture(block: suspend (DshViewModel, Vault, CoroutineScope) -> Unit) {
        val app = TestPrefsApp(UUID.randomUUID().toString()).also { it.attach(inst.targetContext) }
        val vault = Vault(app); vault.put("profile",profile.json().toString())
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val vm = withContext(Dispatchers.Main) { DshViewModel(app) }
        try { withContext(Dispatchers.Main) { block(vm,vault,scope) } }
        finally {
            withContext(Dispatchers.Main) { scope.cancel(); vm.viewModelScope.cancel() }
            app.noBackupFilesDir.deleteRecursively(); inst.targetContext.deleteSharedPreferences("pockethelm_test_${app.namespace}-vault")
        }
    }
    @Test fun coldPendingRestoresWithoutDowngradingExistingRecord() = runBlocking {
        fixture { vm,vault,_ ->
            vault.put(pending("a"),obj("commandId" to "old", "text" to "old send", "submittedAtMs" to 1793896200000L).toString())
            select(vm,"a")
            assertNotNull(vault.get(pending("a")))
            assertEquals("old", vm.state.value.outgoing.single().clientId)
            assertEquals(OutgoingState.UNCERTAIN, vm.state.value.outgoing.single().state)
            assertEquals(1793896200000L, vm.state.value.outgoing.single().createdAt)
            val ledger = field(vm,"outgoingLedger").get(vm) as com.gmch.codexremote.application.OutgoingLedger
            ledger.update(OutgoingKey(profile.identity,"a"),"old") { it.copy(state=OutgoingState.ACCEPTED) }
            select(vm,"a")
            assertEquals(OutgoingState.ACCEPTED, vm.state.value.outgoing.single().state)
            vault.put(pending("b"),obj("commandId" to "legacy", "text" to "legacy").toString())
            select(vm,"b")
            assertEquals(0L, vm.state.value.outgoing.single().createdAt)
        }
    }
    @Test fun backgroundOutcomePreservesForegroundRunningState() = runBlocking {
        fixture { vm,_,_ ->
            val box=field(vm,"outbox").get(vm) as DshOutbox
            box.offer("a",DshQueuedItem("ca","a",1));box.offer("b",DshQueuedItem("cb","b",2))
            state(vm).value=DshState(connected=true,selected=DshOpenSession("b","/review"),promptInFlight=true)
            val method=vm.javaClass.getDeclaredMethod("onTurnOutcome",EngineSessionRef::class.java,String::class.java,DshTurnResult::class.java).apply { isAccessible=true }
            method.invoke(vm,EngineSessionRef(origin,"a","/review"),"ca",DshTurnResult.Responded("end_turn"))
            assertNotNull(box.inFlight("b"))
            assertTrue(vm.state.value.promptInFlight)
        }
    }
    @Test fun reopeningRunningSessionRestoresConfig() = runBlocking {
        fixture { vm,_,_ ->
            val box=field(vm,"outbox").get(vm) as DshOutbox
            box.offer("a",DshQueuedItem("ca","a",1))
            @Suppress("UNCHECKED_CAST") val ids=field(vm,"activeIds").get(vm) as MutableSet<String>
            ids.add("a")
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),promptInFlight=true,
                config=listOf(DshConfigOption("model","cheap",emptyList())))
            vm.back();vm.open(DshSessionRow("a","/review"))
            assertTrue(ids.contains("a")); assertTrue(vm.state.value.promptInFlight)
            assertEquals("cheap",vm.state.value.config.single().currentValue)
        }
    }
    @Test fun concurrentPermissionsRemainIndependentlyAnswerable() = runBlocking {
        fixture { vm,_,_ ->
            val method=vm.javaClass.getDeclaredMethod("onServerRequest",JSONObject::class.java,Continuation::class.java).apply { isAccessible=true }
            fun request(id:String,session:String)=obj("id" to id,"method" to "session/request_permission","params" to obj("sessionId" to session,
                "options" to JSONArray().put(obj("optionId" to "allow-once","name" to "allow","kind" to "allow_once"))))
            val bridge = FakeRpcBridge(vm).also { it.install() }
            try {
                select(vm,"a")
                method.invoke(vm,request("ra","a"),null)
                val first = vm.state.value.permission!!
                method.invoke(vm,request("rb","b"),null)
                assertEquals("ra",vm.state.value.permission!!.rawId)
                assertEquals(2,vm.state.value.permissions.size)
                vm.answerPermission("allow-once", first)
                withTimeout(5_000) { while(bridge.clientWrites.size < 1 || vm.state.value.permissions.size != 1) delay(10) }
                assertEquals("ra",bridge.clientWrites.toList()[0].string("id"))
                assertEquals(1,vm.state.value.permissions.size)
                select(vm,"b")
                val second = vm.state.value.permission!!
                vm.dismissPermission(second)
                withTimeout(5_000) { while(bridge.clientWrites.size < 2 || vm.state.value.permissions.isNotEmpty()) delay(10) }
                assertEquals("rb",bridge.clientWrites.toList()[1].string("id"))
                assertTrue(vm.state.value.permissions.isEmpty())
                method.invoke(vm,request("rb","b"),null)
                vm.answerPermission("allow-once", second) // stale dialog for a reused id
                delay(50)
                assertEquals(2,bridge.clientWrites.size)
                assertEquals(1,vm.state.value.permissions.size)
                vm.disconnectManually()
                assertTrue(vm.state.value.permissions.isEmpty()); assertNull(vm.state.value.permission)
            } finally { bridge.close(); bridge.assertClean() }
        }
    }
    @Test fun newSendCannotOverwriteUnconfirmedReceipt() = runBlocking {
        fixture { vm,vault,scope ->
            var prompts=0
            val rpc=object:RpcEndpoint {
                override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?):JSONObject {
                    check(method=="session/prompt");prompts++;onDispatched?.invoke("wire");awaitCancellation()
                }
                override suspend fun writeNotification(method:String,params:JSONObject)=Unit
            }
            field(vm,"engine").set(vm,DshEngineClient(origin,rpc,scope){_,_,_->})
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),draft="new task",
                outgoing=listOf(OutgoingMessage("a","old","old task",OutgoingState.UNCERTAIN)))
            vault.put(pending("a"),obj("commandId" to "old","text" to "old task").toString())
            vm.send().join()
            assertEquals(0,prompts)
            assertEquals("old",JSONObject(vault.get(pending("a"))!!).string("commandId"))
            assertEquals("new task",vm.state.value.draft)
            assertTrue(vm.state.value.error!!.contains("待确认"))
        }
    }
    @Test fun unknownResultBlocksQueueResumeUntilExplicitAcknowledgement() = runBlocking {
        fixture { vm,vault,scope ->
            val firstResult = CompletableDeferred<JSONObject>()
            var prompts = 0
            val outcome = vm.javaClass.getDeclaredMethod("onTurnOutcome",EngineSessionRef::class.java,String::class.java,DshTurnResult::class.java).apply { isAccessible=true }
            val rpc = object: RpcEndpoint {
                override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?):JSONObject {
                    check(method=="session/prompt"); prompts++; onDispatched?.invoke("wire-$prompts")
                    return if (prompts==1) firstResult.await() else awaitCancellation()
                }
                override suspend fun writeNotification(method:String,params:JSONObject)=Unit
            }
            field(vm,"engine").set(vm,DshEngineClient(origin,rpc,scope){ ref,id,result -> outcome.invoke(vm,ref,id,result) })
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),draft="first")
            vm.send().join()
            val firstId = JSONObject(vault.get(pending("a"))!!).string("commandId")
            vm.draft("second");vm.send().join()
            assertEquals(1,prompts); assertEquals(1,vm.state.value.queue.size)
            assertEquals(firstId,JSONObject(vault.get(pending("a"))!!).string("commandId"))
            firstResult.completeExceptionally(java.io.IOException("lost response"))
            withTimeout(5_000) { while(vm.state.value.promptInFlight) delay(10) }
            val queued = vm.state.value.queue.single()
            vm.promoteQueued(queued);delay(30)
            assertEquals(1,prompts);assertEquals(1,vm.state.value.queue.size)
            assertEquals(firstId,JSONObject(vault.get(pending("a"))!!).string("commandId"))
            vm.acknowledgeAllUncertain()
            assertNull(vault.get(pending("a")))
            vm.promoteQueued(queued)
            withTimeout(5_000) { while(prompts!=2) delay(10) }
            assertEquals(queued.clientId,JSONObject(vault.get(pending("a"))!!).string("commandId"))
        }
    }
    @Test fun foreignFailureCannotClearAnOlderPendingReceipt() = runBlocking {
        fixture { vm,vault,_ ->
            val box=field(vm,"outbox").get(vm) as DshOutbox
            box.offer("a",DshQueuedItem("new","new",1))
            vault.put(pending("a"),obj("commandId" to "old","text" to "old").toString())
            val outcome=vm.javaClass.getDeclaredMethod("onTurnOutcome",EngineSessionRef::class.java,String::class.java,DshTurnResult::class.java).apply { isAccessible=true }
            outcome.invoke(vm,EngineSessionRef(origin,"a","/review"),"new",DshTurnResult.WriteIncomplete("blocked"))
            assertEquals("old",JSONObject(vault.get(pending("a"))!!).string("commandId"))
        }
    }
    @Test fun lateConfigReplyUpdatesOnlyItsOwnSessionCache() = runBlocking {
        fixture { vm,_,scope ->
            val entered=CompletableDeferred<Unit>();val response=CompletableDeferred<JSONObject>()
            val rpc=object:RpcEndpoint {
                override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?):JSONObject {
                    check(method=="session/set_config_option"); entered.complete(Unit);return response.await()
                }
                override suspend fun writeNotification(method:String,params:JSONObject)=Unit
            }
            field(vm,"engine").set(vm,DshEngineClient(origin,rpc,scope){_,_,_->})
            @Suppress("UNCHECKED_CAST") val ids=field(vm,"activeIds").get(vm) as MutableSet<String>
            ids.addAll(listOf("a","b"))
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),config=listOf(DshConfigOption("model","a-old",emptyList())))
            val job=vm.setConfig("model","a-new");entered.await()
            vm.open(DshSessionRow("b","/review"))
            state(vm).value=vm.state.value.copy(config=listOf(DshConfigOption("model","b-model",emptyList())))
            response.complete(obj("configOptions" to JSONArray().put(obj("id" to "model","currentValue" to "a-new","options" to JSONArray()))))
            job.join()
            assertEquals("b-model",vm.state.value.config.single().currentValue)
            vm.open(DshSessionRow("a","/review"))
            assertEquals("a-new",vm.state.value.config.single().currentValue)
            vm.open(DshSessionRow("b","/review"))
            assertEquals("b-model",vm.state.value.config.single().currentValue)
        }
    }
    @Test fun corruptedPendingBlocksDispatchInsteadOfBeingOverwritten() = runBlocking {
        fixture { vm,vault,_ ->
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),draft="new")
            vault.put(pending("a"),"invalid json")
            vm.send().join()
            assertEquals("invalid json",vault.get(pending("a")))
            assertTrue(vm.state.value.outgoing.isEmpty())
            assertEquals("new",vm.state.value.draft)
        }
    }

    @Test fun disconnectedSendNeverCreatesAnInFlightRecord() = runBlocking {
        fixture { vm,_,_ ->
            state(vm).value=DshState(connected=false,selected=DshOpenSession("a","/review"),draft="keep")
            vm.send().join()
            assertTrue(vm.state.value.outgoing.isEmpty())
            assertEquals("keep",vm.state.value.draft)
            assertNull((field(vm,"outbox").get(vm) as DshOutbox).inFlight("a"))
        }
    }

    @Test fun pairedDeepSeekConnectionListsWithoutStartingAnyPrompt() = runBlocking {
        val app = inst.targetContext.applicationContext as android.app.Application
        org.junit.Assume.assumeTrue("Paired profile required for read-only smoke", Vault(app).get("profile") != null)
        val vm = withContext(Dispatchers.Main) { DshViewModel(app).also { it.enter() } }
        try {
            withTimeout(90_000) {
                while (!vm.state.value.connected || !vm.state.value.sessionsFresh) {
                    vm.state.value.error?.let { error(it) }; delay(50)
                }
            }
            assertFalse(vm.state.value.promptInFlight)
            assertTrue(vm.state.value.outgoing.isEmpty())
        } finally {
            val ssh = withContext(Dispatchers.Main) {
                val transport = field(vm,"transport").get(vm) as? SshTransport
                vm.disconnectManually(); transport
            }
            try { if (ssh != null) assertTrue("Read-only smoke must close SSH", ssh.awaitClosed()) }
            finally { withContext(Dispatchers.Main) { vm.viewModelScope.cancel() } }
        }
    }

    @Test fun leavingDuringWriteDoesNotLeaveAnotherSessionSendingForever() = runBlocking {
        fixture { vm,_,scope ->
            val entered=CompletableDeferred<Unit>(); val write=CompletableDeferred<Unit>()
            val rpc=object:RpcEndpoint {
                override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?):JSONObject {
                    check(method=="session/prompt");entered.complete(Unit);write.await();onDispatched?.invoke("wire");awaitCancellation()
                }
                override suspend fun writeNotification(method:String,params:JSONObject)=Unit
            }
            field(vm,"engine").set(vm,DshEngineClient(origin,rpc,scope){_,_,_->})
            @Suppress("UNCHECKED_CAST") val ids=field(vm,"activeIds").get(vm) as MutableSet<String>
            ids.addAll(listOf("a","b"))
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),draft="first")
            val job=vm.send();entered.await();assertTrue(vm.state.value.sending)
            vm.back();write.complete(Unit);job.join()
            vm.open(DshSessionRow("b","/review"))
            assertFalse(vm.state.value.sending);assertFalse(vm.state.value.promptInFlight)
            assertNotNull((field(vm,"outbox").get(vm) as DshOutbox).inFlight("a"))
        }
    }

    @Test fun newInputResumesPausedHeadWithItsOwnCommandIdAndText() = runBlocking {
        fixture { vm,vault,scope ->
            val sent=mutableListOf<String>()
            val first=CompletableDeferred<JSONObject>()
            val enteringWrite=CompletableDeferred<Unit>();val write=CompletableDeferred<Unit>()
            val outcome=vm.javaClass.getDeclaredMethod("onTurnOutcome",EngineSessionRef::class.java,String::class.java,DshTurnResult::class.java).apply { isAccessible=true }
            val rpc=object:RpcEndpoint {
                override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?):JSONObject {
                    check(method=="session/prompt")
                    sent.add(params.getJSONArray("prompt").getJSONObject(0).string("text"))
                    if(sent.size==1) { enteringWrite.complete(Unit);write.await() }
                    onDispatched?.invoke("wire-${sent.size}")
                    return if(sent.size==1) first.await() else awaitCancellation()
                }
                override suspend fun writeNotification(method:String,params:JSONObject)=Unit
            }
            field(vm,"engine").set(vm,DshEngineClient(origin,rpc,scope){ref,id,result -> outcome.invoke(vm,ref,id,result)})
            state(vm).value=DshState(connected=true,selected=DshOpenSession("a","/review"),draft="new input")
            val box=field(vm,"outbox").get(vm) as DshOutbox
            box.offer("a",DshQueuedItem("old-turn","old",1))
            box.offer("a",DshQueuedItem("paused-head","queued first",2))
            box.settle("a","old-turn",DshTurnResult.Responded("cancelled"),true)
            val ledger=field(vm,"outgoingLedger").get(vm) as com.gmch.codexremote.application.OutgoingLedger
            ledger.add(OutgoingKey(profile.identity,"a"),OutgoingMessage("a","paused-head","queued first",OutgoingState.QUEUED))
            val submitting=vm.send();enteringWrite.await()
            assertEquals("",vm.state.value.draft) // the new input is safely queued
            vm.draft("queued first") // a fresh editor draft coincidentally equals the old head
            write.complete(Unit);submitting.join()
            assertEquals(listOf("queued first"),sent)
            assertEquals("paused-head",JSONObject(vault.get(pending("a"))!!).string("commandId"))
            assertEquals("new input",box.queued("a").single().text)
            assertEquals(OutgoingState.QUEUED,vm.state.value.outgoing.single { it.text=="new input" }.state)
            assertEquals(OutgoingState.SENDING,vm.state.value.outgoing.single { it.clientId=="paused-head" }.state)
            assertEquals("queued first",vm.state.value.draft)
            val projection=vm.javaClass.getDeclaredMethod("projectionFor",String::class.java).apply{isAccessible=true}.invoke(vm,"a") as AcpProjection
            projection.apply(obj("sessionUpdate" to "agent_message_chunk","messageId" to "m","content" to obj("type" to "text","text" to "done")))
            first.complete(obj("stopReason" to "end_turn"))
            withTimeout(5_000) { while(sent.size<2) delay(10) }
            assertEquals(listOf("queued first","new input"),sent)
            assertNotEquals("paused-head",JSONObject(vault.get(pending("a"))!!).string("commandId"))
        }
    }

}
