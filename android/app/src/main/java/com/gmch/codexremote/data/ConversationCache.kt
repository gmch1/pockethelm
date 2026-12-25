package com.gmch.codexremote.data

import android.content.Context
import androidx.room.Room
import com.gmch.codexremote.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** One encrypted last-read window per native thread. Never restores live/approval authority. */
internal class ConversationCache(context: Context, private val vault: Vault, private val engine: String = "codex") {
    private val appContext = if (context is android.app.Application) context else context.applicationContext
    private val database: ConversationDatabase
        get() = sharedDatabase(appContext, engine)
    // Digest hits are hints only. Another writer or Room trimming can invalidate them.
    private val lastSaved = object : LinkedHashMap<String, Pair<Long, ByteArray>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, ByteArray>>?) = size > 32
    }

    private fun key(environment: String, id: String): String {
        val address = "$engine:${environment.length}:$environment:$id"
        return MessageDigest.getInstance("SHA-256").digest(address.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun read(environment: String, id: String): ResumeSnapshot? = withContext(Dispatchers.IO) {
        val scope = key(environment, id)
        val row = database.windows().read(scope) ?: return@withContext null
        if (System.currentTimeMillis() - row.observed > 7 * 86_400_000L) return@withContext null
        val value = JSONObject(vault.decrypt(scope, row.ciphertext).toString(Charsets.UTF_8))
        ResumeSnapshot.parse(value).takeIf { it.environment == environment && it.selected?.id == id }
    }

    suspend fun save(snapshot: ResumeSnapshot, observed: Long = System.currentTimeMillis()) {
        val session = snapshot.selected ?: return
        if (snapshot.items.isEmpty()) return
        withContext(Dispatchers.IO) {
            val scope = key(snapshot.environment, session.id)
            val bytes = snapshot.copy(sessions = emptyList(), projects = emptyList()).json().toString().toByteArray()
            if (bytes.size > 1_500_000) return@withContext
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val windows = database.windows()
            val cached = synchronized(lastSaved) { lastSaved[scope] }
            // Refresh retention even when the encrypted content did not change. If the
            // previous version disappeared, fall back to the timestamp-guarded upsert.
            if (cached == null || observed < cached.first || !cached.second.contentEquals(digest) ||
                windows.touch(scope, cached.first, observed) == 0) {
                windows.save(ConversationDatabase.Window(scope, observed, vault.encrypt(scope, bytes)))
            }
            synchronized(lastSaved) {
                val prev = lastSaved[scope]
                if (prev == null || observed >= prev.first) lastSaved[scope] = observed to digest
            }
        }
    }

    companion object {
        private val databases = mutableMapOf<String, ConversationDatabase>()
        @Synchronized
        private fun sharedDatabase(context: Context, engine: String): ConversationDatabase {
            val file = File(context.noBackupFilesDir, "$engine-windows.db")
            return databases.getOrPut(file.absolutePath) {
                Room.databaseBuilder(context, ConversationDatabase::class.java, file.absolutePath).build()
            }
        }
    }
}
