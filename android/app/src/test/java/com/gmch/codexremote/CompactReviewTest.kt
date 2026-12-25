package com.gmch.codexremote
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.Assert.*
import org.junit.Test

class CompactReviewTest {
 @Test fun changedPatchMustInvalidateCitation() {
    val old = TimelineItem("i","fileChange","old","completed",turnId="t",files=listOf(FilePatch("a","old")))
    val quote = reviewFiles(listOf(old)).single().citation(0)
    val changed = old.copy(text="different",originalLength=15000,files=listOf(FilePatch("a","different",true,2000,"0123456789ab")))
    val timeline=linkedMapOf("i" to old)
    applyHistorySnapshot(timeline,listOf(changed),timeline.toMap())
    assertTrue(staleCitation(quote,timeline.values.toList()))
 }
 @Test fun largePatchTailMustRemainAccessible() = runBlocking {
    val diff="+hello\n".repeat(20000)+"+LAST_LINE"
    val rpc=object:RpcEndpoint {
        override suspend fun call(method:String,params:JSONObject,timeout:Long,onResult:(suspend (JSONObject)->Unit)?,onDispatched:((String)->Unit)?) =
            obj("data" to JSONArray().put(obj("turnId" to "t","item" to obj("id" to "i","type" to "fileChange","changes" to JSONArray().put(obj("diff" to diff,"path" to "a"))))))
        override suspend fun writeNotification(method:String,params:JSONObject)=Unit
    }
    val client=CodexEngineClient(EngineOrigin("test","codex","host"),rpc,"/tmp")
    val patch=client.fullFileChanges("thread","t","i").first.single()
    assertTrue("returned length="+patch.diff.length+", truncated="+patch.truncated,patch.truncated || patch.diff.endsWith("+LAST_LINE"))
 }
}
