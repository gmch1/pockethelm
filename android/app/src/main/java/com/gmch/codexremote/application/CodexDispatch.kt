package com.gmch.codexremote.application

import com.gmch.codexremote.*
import com.gmch.codexremote.data.CodexEditorStore
import com.gmch.codexremote.data.UploadJournal
import com.gmch.codexremote.engines.codex.CodexAttachment
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.*
import kotlinx.coroutines.*

/** A single frozen submission. Nothing in the retryable history reader owns this operation. */
internal class CodexDispatch(
    val submission: CodexSubmission,
    val target: SessionInfo,
    private val images: List<ChatAttachment>,
    private val intent: MessageDelivery,
    private val editors: CodexEditorStore,
    private val address: CodexEditorStore.Address,
    private val journal: UploadJournal,
) {
    enum class Phase { Preparing, Protected, Dispatched, Accepted }
    var phase = Phase.Preparing
        private set

    fun bubble(before: List<TimelineItem>): OutgoingMessage {
        val imageLabels = images.joinToString(" ") { "[图片]" }
        return OutgoingMessage(target.id, submission.clientId,
            listOf(submission.text, imageLabels).filter(String::isNotBlank).joinToString(" "),
            OutgoingState.SENDING, createdAt = submission.submittedAt, photos = submission.photos, queueIntent = submission.queued, precedingItemIds = before.takeLast(32).map { it.id })
    }

    /** Persist before dispatch. A cancelled or stale preparation is always distinguishable
     * from a request whose response was lost after the write boundary. */
    suspend fun send(
        sender: CodexEngineClient, attachment: CodexAttachment, current: () -> Boolean,
        uploaded: MutableMap<String, String>, protected: Set<String>, progress: (Int) -> Unit, onDispatch: () -> Unit
    ): EngineReceipt {
        val ref = sender.session(target.id)
        fun validate() = check(current()) { "会话已切换，消息尚未发送" }
        validate()
        val metadata = SessionInfo.parse(attachment.response.getJSONObject("thread"))
        require(metadata.id == target.id) { "恢复目标与发送会话不一致" }
        if (!attachment.unmaterialized) {
            check(attachment.response.string("approvalPolicy") == "never" &&
                attachment.response.optJSONObject("sandbox")?.string("type") == "dangerFullAccess") {
                "服务器未启用 YOLO，未发送任务。请检查服务器策略。"
            }
        } else check(metadata.runtime == "idle") { "会话正在初始化，请稍后刷新再发送；草稿已保留" }
        validateCodexIntent(intent, metadata, target.activeTurnId)
        val files = images.mapIndexed { index, image ->
            validate()
            val path = uploaded[image.id] ?: run {
                progress(index + 1)
                if (image.id !in protected) journal.beforeUpload(image.id)
                validate()
                val result = sender.upload(image)
                validate()
                uploaded[image.id] = result
                result
            }
            EngineAttachment(ref, path, image.fileName, image.mime, image.bytes.toLong())
        }
        val msg = EngineMessage(ref, submission.clientId, submission.text,
            intent, target.activeTurnId, attachments = files)
        val result = sender.sendAttached(msg, attachment) {
            validate()
            withContext(NonCancellable) {
                journal.relinquish(submission.attachmentIds)
                editors.protect(address, submission)
                phase = Phase.Protected
            }
            currentCoroutineContext().ensureActive()
            validate()
            onDispatch()
            phase = Phase.Dispatched
        }
        phase = Phase.Accepted
        return result
    }

    fun definitelyUnsent(cause: Exception): Boolean = when (phase) {
        Phase.Preparing, Phase.Protected -> true
        Phase.Dispatched -> cause is EngineRejectedException || cause is RpcException
        Phase.Accepted -> false
    }
}
