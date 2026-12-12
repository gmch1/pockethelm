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
    private val database by lazy {
        val file = File(context.noBackupFilesDir, "$engine-windows.db")
        Room.databaseBuilder(context, ConversationDatabase::class.java, file.absolutePath).build()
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
            if (bytes.size <= 1_500_000)
                database.windows().save(ConversationDatabase.Window(scope, observed, vault.encrypt(scope, bytes)))
        }
    }
}
