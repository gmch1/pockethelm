package com.gmch.codexremote.data

import com.gmch.codexremote.Vault
import kotlinx.coroutines.*
import java.io.File

/** Only encrypted derived previews go to disk. Original files are never stored here. */
internal class PreviewCache(private val directory: File, private val vault: Vault) {
    suspend fun read(key: String): ByteArray? = withContext(disk) {
        val file = File(directory, key)
        if (file.length() !in 1..MAX_ENTRY + 64L) return@withContext null
        try {
            vault.decrypt(key, file.readBytes()).also { file.setLastModified(System.currentTimeMillis()) }
        } catch (_: Exception) { file.delete(); null }
    }

    suspend fun put(key: String, data: ByteArray) = withContext(disk) {
        if (data.size !in 1..MAX_ENTRY) return@withContext
        try {
            directory.mkdirs()
            val tmp = File.createTempFile("preview", ".part", directory)
            try {
                tmp.writeBytes(vault.encrypt(key, data))
                if (!tmp.renameTo(File(directory, key))) return@withContext
            } finally { tmp.delete() }
            var total = 0L
            directory.listFiles()?.sortedByDescending { it.lastModified() }?.forEachIndexed { i, f ->
                total += f.length()
                if (i >= 512 || total > 64L * 1024 * 1024 || f.name.endsWith(".part")) f.delete()
            }
        } catch (_: Exception) { /* Cache pressure must not make a valid preview fail. */ }
    }

    companion object {
        private const val MAX_ENTRY = 2 * 1024 * 1024
        private val disk = Dispatchers.IO.limitedParallelism(1)
    }
}
