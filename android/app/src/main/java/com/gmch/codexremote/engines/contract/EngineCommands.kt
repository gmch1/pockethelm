package com.gmch.codexremote.engines.contract

internal enum class MessageDelivery { Auto, Start, Queue, Steer }
internal enum class ReceiptDelivery { Accepted, Queued, Steered }
internal data class EngineChoice(val origin: EngineOrigin, val provider: String = "", val model: String,
    val level: String = "", val guard: String = "", val kind: String = "", val label: String = model)
internal data class EngineCreateRequest(val commandId: String, val workspacePath: String,
    val title: String = "", val projectId: String = "", val choice: EngineChoice? = null)
internal data class EngineMessage(val session: EngineSessionRef, val commandId: String, val text: String,
    val delivery: MessageDelivery = MessageDelivery.Auto, val expectedRunId: String = "", val choice: EngineChoice? = null,
    val attachments: List<EngineAttachment> = emptyList())
internal data class EngineAttachment(val session: EngineSessionRef, val reference: String,
    val fileName: String, val mime: String, val bytes: Long)
internal data class EngineReceipt(val commandId: String, val delivery: ReceiptDelivery,
    val session: EngineSessionRef, val runId: String = "", val queued: EngineQueuedMessage? = null)
internal interface EngineCreatedSession { val session: EngineSession }
internal data class EngineSessionSnapshot(val session: EngineSessionRef, val title: String,
    val history: HistoryPage, val running: Boolean?, val runId: String = "", val canInterrupt: Boolean = false,
    val queue: List<EngineQueuedMessage> = emptyList(), val selection: EngineChoice? = null)
internal data class EngineQueuedMessage(val id: String, val clientId: String, val text: String, val photos: MessagePhotos? = null,
    val hostRevision: Long = 0, val hostState: String = "")
internal class EngineRejectedException(val reason: String, message: String) : Exception(message)
internal class EngineCreationUnconfirmed(val session: EngineSessionRef?, cause: Throwable) : Exception(cause.message, cause)
