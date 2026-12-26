package com.gmch.codexremote.engines.contract

/** Logical source identity, stable across reconnects but not across environments or
 * configured runtime instances. A client is additionally bound to one live transport. */
internal data class EngineOrigin(val environment: String, val engine: String, val instance: String) {
    init { require(environment.isNotBlank() && engine.isNotBlank() && instance.isNotBlank()) }
}
internal data class EngineSessionRef(val origin: EngineOrigin, val nativeId: String,
    val workspacePath: String = "", val workspaceIdentity: String = "") {
    init { require(nativeId.isNotBlank()) }
}
internal interface EngineSession {
    val ref: EngineSessionRef
    val title: String
    val path: String
    val updatedAtMillis: Long
}
internal interface EngineProject {
    val origin: EngineOrigin
    val nativeId: String
    val title: String
    val roots: List<String>
}
internal data class SessionCursor(val origin: EngineOrigin, val token: String)
internal data class HistoryCursor(val session: EngineSessionRef, val token: String)
internal data class SessionQuery(val cursor: SessionCursor? = null, val limit: Int? = null) {
    init { require(limit == null || limit in 1..100) }
}
internal data class SessionPage<out S : EngineSession>(val items: List<S>, val next: SessionCursor?)
internal data class ProjectCatalog<out P : EngineProject>(val projects: List<P>)
/** Ordered image slots. An empty ID is an image without a supported local reference. */
data class MessagePhotos(val ids: List<String>, val caption: String)

internal data class EngineTimelineItem(val id: String, val kind: String, val text: String,
    val status: String = "", val clientId: String = "", val entityId: String = "", val timestampMs: Long = 0, val photos: MessagePhotos? = null,
    val turnId: String = "", val originalLength: Int = 0,
    val files: List<com.gmch.codexremote.FilePatch> = emptyList())
/** Items are oldest-to-newest within this window; this is not a full-history reset. */
internal data class HistoryPage(val session: EngineSessionRef, val items: List<EngineTimelineItem>,
    val next: HistoryCursor?)
