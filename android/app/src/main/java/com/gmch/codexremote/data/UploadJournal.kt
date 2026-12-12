package com.gmch.codexremote.data

import com.gmch.codexremote.*
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

/** A write-ahead list of never-submitted uploads. Uncertain submissions must never be reclaimed. */
internal class UploadJournal(private val vault: Vault, private val environment: String) {
    private val key = "upload-v1:$environment"
    private val mutex = Mutex()
    private fun pending() = JSONArray(vault.get(key) ?: "[]").strings()
        .filter(ImagePolicy::isUploadId).toMutableSet()
    private fun save(ids: Set<String>) = vault.put(key, if (ids.isEmpty()) null else JSONArray(ids.toList()).toString())

    suspend fun beforeUpload(id: String) = withContext(Dispatchers.IO) {
        require(ImagePolicy.isUploadId(id))
        mutex.withLock { save(pending() + id) }
    }
    suspend fun relinquish(ids: Set<String>) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) { mutex.withLock { save(pending() - ids) } }
    }
    suspend fun cleanup(rpc: RpcEndpoint, only: Set<String>? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ids = pending()
            val candidates = if (only == null) ids.toList() else ids.intersect(only)
            for (id in candidates) {
                try {
                    rpc.call("fs/remove", obj("path" to ImagePolicy.codexPath(id), "force" to true), timeout = 5000)
                    ids.remove(id)
                    save(ids)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { break } // Retain failures for the next connection.
            }
        }
    }
}
