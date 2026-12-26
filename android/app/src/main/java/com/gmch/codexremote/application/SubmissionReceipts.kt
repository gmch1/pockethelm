package com.gmch.codexremote.application

import com.gmch.codexremote.*
import com.gmch.codexremote.data.CodexEditorStore
import com.gmch.codexremote.engines.contract.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Reconcile ACKs, queue snapshots and history with the same persisted submission.
 * A transport acknowledgement alone does not establish that the model read the text. */
internal class SubmissionReceipts(
    private val mutable: MutableStateFlow<UiState>,
    private val workspace: CodexWorkspace,
    private val editors: CodexEditorStore,
    private val ledger: OutgoingLedger,
    private val address: (String) -> CodexEditorStore.Address,
    private val flushDraftNow: suspend () -> Unit,
    private val awaitEditor: suspend () -> Unit,
) {
    val submitting = mutableMapOf<OutgoingKey, String>()

    suspend fun accept(key: OutgoingKey, location: CodexEditorStore.Address, submission: CodexSubmission, sent: EngineReceipt) {
        check(sent.commandId == submission.clientId && sent.session.nativeId == key.sessionId)
        val (settled, ack) = when (sent.delivery) {
            ReceiptDelivery.Steered -> OutgoingState.ACCEPTED to "已插入"
            ReceiptDelivery.Queued -> OutgoingState.QUEUED to "已排队"
            ReceiptDelivery.Accepted -> OutgoingState.ACCEPTED to "已接收"
        }
        ledger.update(key, submission.clientId) { it.copy(state = settled, receipt = ack) }
        resolve(key, location, submission, delivered = true)
    }

    suspend fun resolve(key: OutgoingKey, location: CodexEditorStore.Address,
        submission: CodexSubmission, delivered: Boolean) {
        // Ensure any draft typed during send() reaches disk before editors.resolve() checks ownsDraft.
        if (mutable.value.profile.identity == key.env && mutable.value.selected?.id == key.sessionId) flushDraftNow()
        val archived = editors.resolve(location, submission, delivered)
        if (mutable.value.profile.identity == key.env && mutable.value.selected?.id == key.sessionId && mutable.value.editorLoading) awaitEditor()
        val released = delivered && submitting.remove(key, submission.clientId)
        mutable.update { state ->
            if (state.profile.identity != key.env) return@update state
            if (state.selected?.id != key.sessionId) return@update if (key in submitting) state
                else state.copy(pendingSessions = state.pendingSessions - key.sessionId)
            if (state.uncertain?.string("clientId") != submission.clientId)
                return@update if (released) state.copy(sending = false, uploadStatus = null) else state
            val clear = delivered && submission.ownsDraft(state.draft, state.draftRevision)
            state.copy(uncertain = null, pendingSessions = state.pendingSessions - key.sessionId,
                recoveredQueue = if (archived) state.uncertain else state.recoveredQueue,
                sending = if (released) false else state.sending, uploadStatus = if (released) null else state.uploadStatus,
                attachmentsBusy = if (released && !submission.fromQueue && submission.attachmentIds.isNotEmpty()) false else state.attachmentsBusy,
                draft = if (clear) "" else state.draft,
                draftRevision = if (clear) "" else state.draftRevision,
                attachments = if (delivered) submission.remaining(state.attachments) else state.attachments)
        }
    }

    suspend fun reconcile(id: String, confirmedIds: Set<String> = emptySet()) {
        val state = mutable.value
        if (state.selected?.id != id) return
        val submission = state.uncertain?.let(CodexSubmission::restore) ?: return
        if (submission.confirmed(workspace.thread(id).items.values, state.queue, confirmedIds))
            resolve(OutgoingKey(state.profile.identity, id), address(id), submission, delivered = true)
    }
}
