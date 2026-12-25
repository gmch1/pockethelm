package com.gmch.codexremote.data

import com.gmch.codexremote.Vault
import com.gmch.codexremote.ChatAttachment
import java.io.File
import com.gmch.codexremote.application.CodexSubmission
import com.gmch.codexremote.string
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Single ordered I/O lane. Acknowledgements clear only the exact persisted editor revision.
 * Image manifests and their encrypted files are updated in the same I/O lane. */
internal class CodexEditorStore(private val vault: Vault, directory: File) {
    private val images = DraftImages(directory, vault)
    data class Address(val draft: String, val pending: String) {
        val photos = "$draft:images"
        val revision = "$draft:revision"
        val recovered = "$pending:recovered"
    }
    data class Editor(val text: String, val revision: String, val pending: JSONObject?, val recovered: JSONObject?,
        val attachments: List<ChatAttachment>, val expired: Boolean)
    // A replacement ViewModel must not load a draft ahead of its predecessor's final write.
    companion object {
        private val disk = Dispatchers.IO.limitedParallelism(1)
    }

    suspend fun load(key: Address) = withContext(disk) {
        val draft = vault.get(key.draft).orEmpty()
        val pending = vault.get(key.pending)?.let(::JSONObject)
        val revision = vault.get(key.revision) ?: if (draft.isNotEmpty()) {
            // Migrate an unversioned editor once. An old pending receipt cannot prove
            // ownership of this text merely because the two strings happen to match.
            java.util.UUID.randomUUID().toString().also { vault.put(key.revision, it) }
        } else ""
        val (attachments, expired) = images.load(key.photos)
        Editor(draft, revision, pending, vault.get(key.recovered)?.let(::JSONObject), attachments, expired)
    }

    suspend fun addPhoto(key: Address, image: ChatAttachment) = withContext(disk) { images.store(key.photos, image) }
    suspend fun removePhoto(key: Address, id: String) = withContext(disk) { images.remove(key.photos, setOf(id)) }

    suspend fun edit(key: Address, text: String, revision: String, isCurrent: () -> Boolean = { true }) = withContext(disk) {
        if (!isCurrent()) return@withContext
        vault.commitValues(mapOf(key.draft to text, key.revision to revision))
    }

    suspend fun protect(key: Address, submission: CodexSubmission) = withContext(disk) {
        check(vault.get(key.pending) == null) { "上一条消息仍待核对，未发送" }
        vault.put(key.pending, submission.receipt().toString())
    }

    suspend fun forgetRecovery(key: Address, clientId: String) = withContext(disk) {
        val raw = vault.get(key.recovered) ?: return@withContext
        if (JSONObject(raw).string("clientId") == clientId) vault.put(key.recovered, null)
    }

    suspend fun resolve(key: Address, submission: CodexSubmission, delivered: Boolean): Boolean = withContext(disk) {
        val raw = vault.get(key.pending) ?: return@withContext false
        if (JSONObject(raw).string("clientId") != submission.clientId) return@withContext false
        val changes = mutableMapOf<String, String?>(key.pending to null)
        if (delivered && submission.ownsDraft(vault.get(key.draft).orEmpty(), vault.get(key.revision).orEmpty())) {
            changes[key.draft] = null
            changes[key.revision] = null
        }
        // Old builds could die between deleting a queued entry and steering it.
        // Manual release must leave a durable copy, even when a different draft is open.
        val archive = submission.fromQueue && !delivered
        if (archive) changes[key.recovered] = raw
        if (delivered && !submission.fromQueue) images.remove(key.photos, submission.attachmentIds)
        vault.commitValues(changes)
        archive
    }
}
