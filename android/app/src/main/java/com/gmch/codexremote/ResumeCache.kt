package com.gmch.codexremote

import android.content.Context
import com.gmch.codexremote.engines.contract.MessagePhotos
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Include the provisioned environment and root, not just an SSH endpoint reused by another host.
internal val ConnectionProfile.resumeIdentity: String get() = identity
internal const val BACKGROUND_GRACE_MS = 30_000L

/** Read-only presentation data. No connection, execution ID, quota, queue or confirmed settings. */
internal data class ResumeSnapshot(
    val environment: String, val tab: Int = 0,
    val sessions: List<SessionInfo> = emptyList(), val projects: List<String> = emptyList(),
    val selected: SessionInfo? = null, val items: List<TimelineItem> = emptyList()
) {
    fun json(): JSONObject = obj("version" to 1, "environment" to environment, "tab" to tab,
        "sessions" to JSONArray(sessions.take(60).map(::sessionJson)), "projects" to JSONArray(projects.take(100)),
        "selected" to selected?.let(::sessionJson),
        "items" to JSONArray(boundedItems(items).map { obj("id" to it.id, "kind" to it.kind, "text" to it.text,
            "status" to it.status, "clientId" to it.clientId, "entityId" to it.entityId, "timestampMs" to it.timestampMs,
            "turnId" to it.turnId, "originalLength" to it.originalLength, "photoIds" to it.photos?.let { photos -> JSONArray(photos.ids) },
            "caption" to it.photos?.caption) }))

    companion object {
        fun codex(s: UiState) = ResumeSnapshot(s.profile.resumeIdentity, s.tab, s.sessions, s.projects, s.selected, s.items)
        private fun sessionJson(s: SessionInfo) = obj("id" to s.id, "name" to s.title, "cwd" to s.cwd,
            "preview" to s.preview.take(500), "status" to obj("type" to "notLoaded"), "updatedAt" to s.updatedAt, "model" to s.model)
        internal fun boundedItems(items: List<TimelineItem>): List<TimelineItem> {
            var remaining = 240_000
            return items.takeLast(80).asReversed().mapNotNull { item ->
                if (remaining <= 0) null else {
                    val limit = minOf(12_000, remaining)
                    val text = if (item.text.length > limit) boundedText(item.text, limit) else item.text
                    remaining -= text.length
                    item.copy(text = text, originalLength = if (item.text.length > limit) maxOf(item.originalLength, item.text.length) else item.originalLength, photos = item.photos?.let { photos ->
                        photos.copy(caption = photos.caption.take(limit), ids = photos.ids.take(ImagePolicy.MESSAGE_MAX))
                    })
                }
            }.asReversed()
        }
        fun parse(j: JSONObject): ResumeSnapshot {
            require(j.optInt("version") == 1)
            return ResumeSnapshot(j.getString("environment"), j.optInt("tab").coerceIn(0, 2),
                j.optJSONArray("sessions").objects().take(60).map(SessionInfo::parse), j.optJSONArray("projects").strings().take(100),
                j.optJSONObject("selected")?.let(SessionInfo::parse),
                j.optJSONArray("items").objects().takeLast(80).map { TimelineItem(it.getString("id"), it.getString("kind"), it.getString("text"), it.string("status"), it.string("clientId"), it.string("entityId"), messageTimestamp(it.opt("timestampMs")),
                    it.optJSONArray("photoIds")?.strings()?.let { ids -> MessagePhotos(ids, it.string("caption")) }, it.string("turnId"), it.optInt("originalLength")) })
        }
    }
}

/** One bounded encrypted snapshot per engine; no Android backup, plaintext temp file or transcript archive. */
internal class ResumeCache(context: Context, engine: String) {
    private val vault = Vault(context)
    private val name = "resume-v1-$engine"
    private val file = AtomicFile(File(context.noBackupFilesDir, "$name.bin"))
    suspend fun read(environment: String): ResumeSnapshot? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching {
                if (!file.baseFile.exists() || file.baseFile.length() > MAX_BYTES ||
                    System.currentTimeMillis() - file.baseFile.lastModified() > 7 * 86_400_000L) return@synchronized null
                val snapshot = ResumeSnapshot.parse(JSONObject(vault.decrypt(name, file.readFully()).toString(Charsets.UTF_8)))
                snapshot.takeIf { it.environment == environment }
            }.getOrNull() // Corrupt/expired caches must never block authentication or reconnect.
        }
    }
    suspend fun write(snapshot: ResumeSnapshot, observedAt: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            // A finishing write from a destroyed Activity must not replace a newer instance's snapshot.
            if (file.baseFile.lastModified() > observedAt) return@synchronized
            val bytes = vault.encrypt(name, snapshot.json().toString().toByteArray(Charsets.UTF_8))
            require(bytes.size <= MAX_BYTES)
            val output = file.startWrite()
            try { output.write(bytes); file.finishWrite(output) }
            catch (t: Throwable) { file.failWrite(output); throw t }
        }
    }
    companion object {
        private val lock = Any()
        private const val MAX_BYTES = 2 * 1024 * 1024L
    }
}
