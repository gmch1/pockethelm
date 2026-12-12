package com.gmch.codexremote.data

import android.util.AtomicFile
import com.gmch.codexremote.*
import org.json.JSONArray
import java.io.File

/** Only processed images, never a source URI. Serialized by CodexEditorStore. */
internal class DraftImages(private val directory: File, private val vault: Vault) {
    private val ttl = 24L * 60 * 60 * 1000
    private fun file(key: String, id: String) = AtomicFile(File(directory, digestParts(key, id)))
    private fun prune() {
        var retained = 0L
        val now = System.currentTimeMillis()
        directory.listFiles()?.filter { it.name.length == 64 }?.sortedByDescending { it.lastModified() }?.forEach {
            if (now - it.lastModified() > ttl || retained + it.length() > 96L * 1024 * 1024) AtomicFile(it).delete()
            else retained += it.length()
        }
    }
    fun store(key: String, image: ChatAttachment) {
        require(image.bytes in 1..ImagePolicy.OUTPUT_MAX_BYTES && ImagePolicy.isUploadId(image.id))
        directory.mkdirs()
        val target = file(key, image.id)
        val out = target.startWrite()
        try {
            out.write(vault.encrypt("$key:${image.id}", image.data))
            target.finishWrite(out)
        } catch (e: Throwable) {
            target.failWrite(out)
            throw e
        }
        val rows = index(key).filterNot { it.string("id") == image.id }
        check(rows.size < ImagePolicy.MESSAGE_MAX)
        vault.put(key, JSONArray(rows).put(obj("id" to image.id, "name" to image.displayName)).toString())
        prune()
    }
    private fun index(key: String) = vault.get(key)?.let { JSONArray(it).objects() }.orEmpty()
    fun load(key: String): Pair<List<ChatAttachment>, Boolean> {
        prune()
        val missing = mutableSetOf<String>()
        val valid = index(key).mapNotNull { row ->
            val id = row.string("id")
            val target = file(key, id)
            if (!ImagePolicy.isUploadId(id) || !target.baseFile.exists() ||
                target.baseFile.length() !in 1..(ImagePolicy.OUTPUT_MAX_BYTES + 128)) {
                missing += id
                null
            } else ChatAttachment(id, vault.decrypt("$key:$id", target.readFully()), row.string("name"))
        }
        if (missing.isNotEmpty()) remove(key, missing)
        return valid to missing.isNotEmpty()
    }
    fun remove(key: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        val left = index(key).filterNot { it.string("id") in ids }
        vault.put(key, if (left.isEmpty()) null else JSONArray(left).toString())
        ids.forEach { file(key, it).delete() }
    }
}
