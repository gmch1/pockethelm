package com.gmch.codexremote

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import com.gmch.codexremote.engines.contract.MessagePhotos
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import com.gmch.codexremote.transport.RpcEndpoint
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
    pairs.forEach { (k, v) -> if (v != null) put(k, v) }
}
fun JSONObject.string(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback)
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else
    (0 until length()).map { optString(it) }
fun textInput(text: String) = JSONArray().put(obj("type" to "text", "text" to text))
/** Codex local-image input item: the path is App-generated and points at dev-machine /tmp. */
fun imageInput(path: String) = obj("type" to "localImage", "path" to path, "detail" to "auto")
/** Message input mixing optional text with images: no empty text item for image-only sends. */
fun messageInput(text: String, imagePaths: List<String> = emptyList()): JSONArray {
    val input = if (text.isNotBlank()) textInput(text) else JSONArray()
    imagePaths.forEach { input.put(imageInput(it)) }
    return input
}
fun shellQuote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"

/** Placeholder label for image input items in timelines — never the path or data URL. */
fun imageItemLabel(item: JSONObject): String = when (item.string("type")) {
    "image", "localImage" -> "[图片]"
    else -> item.string("text", "[${item.string("type")}]")
}

/** Preserve literal caption text, even when the user types "[图片]". Do not store image URLs. */
private fun photos(blocks: List<JSONObject>): MessagePhotos? {
    val (images, caption) = blocks.partition { it.string("type") in setOf("localImage", "image") }
    if (images.isEmpty()) return null
    return MessagePhotos(images.map {
        if (it.string("type") == "localImage") ImagePolicy.idFromPath(it.string("path")).orEmpty() else ""
    }, caption.joinToString("\n", transform = ::imageItemLabel).takeLast(120_000))
}

data class SessionInfo(
    val id: String, val title: String, val cwd: String, val preview: String,
    val runtime: String, val updatedAt: Long, val model: String = "",
    val lastTurnStatus: String = "", val activeTurnId: String = "",
    val activeFlags: Set<String> = emptySet(), val canAcceptDirectInput: Boolean? = null,
    val readRevision: String = "", val unread: Boolean = false, val archived: Boolean = false
) {
    val waitingForInput get() = runtime == "active" && "waitingOnUserInput" in activeFlags
    val waitingForApproval get() = runtime == "active" && "waitingOnApproval" in activeFlags
    val project get() = cwd.trimEnd('/').substringAfterLast('/').ifBlank { cwd }
    val status get() = when {
        archived -> "已归档"
        waitingForInput -> "等待输入"
        waitingForApproval -> "等待批准"
        runtime == "active" -> "执行中"
        lastTurnStatus == "failed" || runtime == "systemError" -> "失败"
        lastTurnStatus == "interrupted" -> "已中断"
        lastTurnStatus == "completed" -> "已完成"
        runtime == "notLoaded" -> "未加载"
        else -> "空闲"
    }
    companion object {
        fun parse(j: JSONObject): SessionInfo {
            val turn = j.optJSONArray("turns").objects().lastOrNull()
            val name = j.string("name").ifBlank { j.string("preview").lineSequence().firstOrNull().orEmpty() }
            return SessionInfo(j.getString("id"), name.ifBlank { "新会话" }.take(120), j.string("cwd"),
                j.string("preview"), j.optJSONObject("status")?.string("type") ?: "notLoaded",
                j.optLong("updatedAt"), j.string("model"), turn?.string("status").orEmpty(),
                if (turn?.string("status") == "inProgress") turn.string("id") else "",
                j.optJSONObject("status")?.optJSONArray("activeFlags").strings().toSet(),
                j.opt("canAcceptDirectInput") as? Boolean)
        }
    }
}

data class TimelineItem(val id: String, val kind: String, val text: String, val status: String = "", val clientId: String = "",
                        val entityId: String = "", val timestampMs: Long = 0, val photos: MessagePhotos? = null,
                        val turnId: String = "", val originalLength: Int = 0, val files: List<FilePatch> = emptyList()) {
    companion object {
        fun parse(j: JSONObject): TimelineItem {
            val type = j.string("type")
            val input = if (type == "userMessage") j.optJSONArray("content").objects() else emptyList()
            val imagePath = when (type) {
                "imageView" -> j.string("path")
                "imageGeneration" -> j.string("savedPath")
                else -> ""
            }
            val changes = if (type == "fileChange") j.optJSONArray("changes").objects().map {
                FilePatch(
                    path = it.string("path"),
                    diff = it.string("diff").take(MAX_ITEM_TEXT),
                    truncated = it.optBoolean("pockethelmTruncated", false) || it.string("diff").length > MAX_ITEM_TEXT,
                    originalLines = it.optInt("pockethelmOriginalLines", 0).coerceAtLeast(0),
                    versionOverride = it.string("pockethelmVersion"),
                    localDigest = if (it.string("diff").length > MAX_ITEM_TEXT && !it.optBoolean("pockethelmTruncated"))
                        com.gmch.codexremote.data.digestParts(it.string("diff")) else ""
                )
            } else emptyList()
            val text = timelineItemText(type, j, imagePath)
            val status = if (type == "dynamicToolCall" && j.opt("success") == false) "failed" else j.string("status")
            val serverOriginal = j.optInt("pockethelmOriginalLength", 0).coerceAtLeast(0)
            val serverTruncated = j.optBoolean("pockethelmTruncated", false) || changes.any { it.truncated }
            val originalLength = maxOf(
                serverOriginal,
                if (text.length > MAX_ITEM_TEXT) text.length else if (serverTruncated) 1 else 0
            )
            return TimelineItem(j.string("id"), type, boundedText(text), status, j.string("clientId"),
                entityId = if (type == "imageGeneration" && !j.isNull("failure")) "" else imagePath, timestampMs = messageTimestamp(j.opt("startedAtMs")), photos = photos(input),
                turnId = j.string("turnId"), originalLength = originalLength, files = changes)
        }
    }
}

data class QueuedMessage(val id: String, val clientId: String, val text: String, val photos: MessagePhotos? = null,
    val hostRevision: Long = 0, val hostState: String = "") {
    companion object {
        fun parse(j: JSONObject): QueuedMessage {
            val input = j.optJSONArray("input").objects()
            return QueuedMessage(j.string("id"), j.string("clientUserMessageId"),
                input.joinToString("\n") {
                    when (it.string("type")) {
                        "image", "localImage" -> "[图片]"
                        else -> it.string("text").ifBlank { "[附件]" }
                    }
                }, photos(input), j.optLong("hostRevision"), j.string("hostState"))
        }
    }
}

/**
 * A server-initiated approval request awaiting this client's answer. The request id is
 * echoed back verbatim when answering: [key] keeps number 7 and string "7" distinct, and
 * [generation] binds the card to the connection it arrived on so a stale answer can never
 * be written to a new connection.
 */
data class PendingApproval(
    val key: String, val rawId: Any, val generation: Int, val kind: String,
    val threadId: String, val turnId: String, val itemId: String,
    val body: String, val cwd: String, val grantRoot: String,
    val stringDecisions: List<String>, val hasObjectDecisions: Boolean,
    val advertised: Boolean, val sent: Boolean = false
) {
    /** Buttons this client may render: the supported set, intersected with the server's
     *  list when it advertised one. An advertised list with no renderable entries means
     *  this client cannot answer at all — not a license to show every button. */
    val decisions: List<String> get() =
        if (!advertised) DECISIONS else (DECISIONS + "cancel").filter { it in stringDecisions }

    companion object {
        val DECISIONS = listOf("accept", "acceptForSession", "decline")

        /** Type-sensitive identity: JSON number 7 and string "7" are different requests. */
        fun keyOf(id: Any?) = when (id) {
            is String -> "s:$id"
            is Int, is Long -> "n:$id"
            else -> "u:${id?.javaClass?.simpleName ?: "null"}:$id"
        }

        fun parse(message: JSONObject, generation: Int): PendingApproval? {
            val method = message.string("method")
            if (!message.has("id")) return null
            val p = message.optJSONObject("params") ?: JSONObject()
            val kind = when (method) {
                "item/commandExecution/requestApproval" ->
                    if (p.string("kind") == "writeStdin") "writeStdin" else "command"
                "item/fileChange/requestApproval" -> "fileChange"
                else -> return null
            }
            // Elements are the decisions themselves: plain strings, or object-form policy
            // amendments this client cannot render (surfaced via hasObjectDecisions).
            val advertised = p.optJSONArray("availableDecisions")
            val strings = mutableListOf<String>()
            var hasObjects = false
            if (advertised != null) (0 until advertised.length()).forEach { i ->
                when (val element = advertised.opt(i)) {
                    is String -> strings.add(element)
                    else -> if (element != null) hasObjects = true
                }
            }
            return PendingApproval(
                key = keyOf(message.opt("id")), rawId = message.opt("id")!!, generation = generation,
                kind = kind, threadId = p.string("threadId"), turnId = p.string("turnId"),
                itemId = p.string("itemId"),
                body = if (kind == "fileChange") p.string("reason") else p.string("command"),
                cwd = p.string("cwd"), grantRoot = p.string("grantRoot"),
                stringDecisions = strings.distinct(), hasObjectDecisions = hasObjects,
                advertised = advertised != null)
        }
    }
}

/** Called at the snapshot's position in the RPC stream, before subsequent deltas. */
internal fun applyHistorySnapshot(
    timeline: MutableMap<String, TimelineItem>, snapshot: List<TimelineItem>, baseline: Map<String, TimelineItem>
) {
    val snapshotIds = snapshot.mapTo(HashSet()) { it.id }
    val unlisted = timeline.filter { (id, item) -> id !in snapshotIds && baseline[id] != item }
    val prior = timeline.toMap()
    timeline.clear()
    snapshot.forEach { item ->
        val prev = prior[item.id]
        val keepHydrated = prev != null && prev.kind == item.kind && prev.turnId == item.turnId &&
            prev.status == item.status &&
            item.kind == "fileChange" && item.files.any { it.truncated } &&
            prev.files.size == item.files.size && item.files.indices.all { index ->
                val old = prev.files[index]
                val next = item.files[index]
                !old.truncated && old.path == next.path && if (next.truncated) {
                    next.versionOverride.isNotBlank() &&
                        ReviewFile(item.turnId, item.id, old).version == next.versionOverride
                } else old.diff == next.diff
            }
        val merged = if (keepHydrated) item.copy(text = prev.text, originalLength = prev.originalLength, files = prev.files) else item
        timeline[item.id] = merged.copy(
            timestampMs = merged.timestampMs.takeIf { it > 0 } ?: prev?.timestampMs ?: 0,
            clientId = merged.clientId.ifBlank { if (merged.kind == "userMessage") prev?.takeIf { it.kind == "userMessage" }?.clientId.orEmpty() else "" }
        )
    }
    // Keep new live items that were not included in this history page.
    timeline.putAll(unlisted)
}

class RpcException(val code: Int, message: String, val details: String? = null) : Exception(message)

/** The server answered with a definite command rejection (rejected/stale/failed). */
class AckRejectedException(message: String) : Exception(message)

/** JSONL only: no terminal, no shell output scraping, no retry of write requests. */
class RpcClient(
    input: InputStream, private val output: OutputStream,
    private val onEvent: suspend (JSONObject) -> Unit,
    private val onClosed: (Throwable) -> Unit
) : Closeable, RpcEndpoint {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Request(
        val result: CompletableDeferred<JSONObject>, val onResult: (suspend (JSONObject) -> Unit)?
    )
    private val pending = ConcurrentHashMap<String, Request>()
    private val serial = AtomicLong(0)
    private val writes = Mutex()
    private val dispatchQueue = Channel<suspend () -> Unit>(2048)
    private val consumer: Job
    @Volatile private var closed = false
    private val reader = input.bufferedReader(Charsets.UTF_8)

    init {
        // Single FIFO consumer preserves strict wire order between notifications and
        // request.onResult snapshots while keeping the SSH reader loop non-blocking.
        consumer = scope.launch {
            try {
                for (task in dispatchQueue) {
                    task()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!closed) { fail(t); onClosed(t) }
            }
        }
        scope.launch {
            try {
                while (isActive) {
                    val line = reader.readLine() ?: throw java.io.EOFException("SSH 通道已关闭")
                    if (line.isBlank()) continue
                    val message = JSONObject(line)
                    if (message.has("method")) {
                        dispatchQueue.send {
                            try {
                                onEvent(message)
                            } catch (e: CancellationException) {
                                // Only stop the consumer if the connection scope itself was cancelled.
                                currentCoroutineContext().ensureActive()
                            } catch (_: Throwable) {
                                // Isolate single-event parse/UI failures so one bad notification
                                // never tears down the entire SSH/RPC session.
                            }
                        }
                    } else pending[message.string("id")]?.let { request ->
                        dispatchQueue.send {
                            try {
                                // Apply snapshots in wire order, not in the caller's later continuation.
                                // Subsequent queued deltas wait until this callback returns.
                                if (!message.has("error") && request.result.isActive)
                                    withContext(request.result) {
                                        request.onResult?.invoke(message.optJSONObject("result") ?: obj())
                                    }
                                request.result.complete(message)
                            } catch (e: CancellationException) {
                                request.result.completeExceptionally(e)
                                currentCoroutineContext().ensureActive()
                            } catch (t: Throwable) {
                                request.result.completeExceptionally(t)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!closed) {
                    // Drain already-buffered responses/events before failing remaining pending
                    // calls and firing onClosed so no onEvent arrives after onClosed.
                    dispatchQueue.close()
                    withTimeoutOrNull(2_000) { consumer.join() }
                    if (!closed) { fail(t); onClosed(t) }
                }
            }
        }
    }

    override suspend fun call(
        method: String, params: JSONObject, timeout: Long,
        onResult: (suspend (JSONObject) -> Unit)?,
        onDispatched: ((requestId: String) -> Unit)?
    ): JSONObject {
        check(!closed) { "连接已关闭" }
        val id = serial.incrementAndGet().toString()
        val result = CompletableDeferred<JSONObject>()
        pending[id] = Request(result, onResult)
        // Output can block independently of the caller (JSch / pipe backpressure).
        // Keep the worker in the connection scope, so cancellation/timeout can return
        // and ask the transport owner to close the underlying streams.
        val budget = minOf(timeout, currentCoroutineContext()[RecoveryDeadline]?.remainingMillis() ?: timeout,
            if (currentCoroutineContext()[RecoveryDeadline] != null) 45_000L else timeout)
        if (budget <= 0) { pending.remove(id); throw RecoveryTimeout() }
        val writing = java.util.concurrent.atomic.AtomicBoolean(false)
        val written = java.util.concurrent.atomic.AtomicBoolean(false)
        val writeState = Any()
        var abandoned = false
        var writer: Deferred<Unit>? = null
        fun retireIncompleteWrite() {
            if (closed || written.get()) return
            val error = java.io.IOException("连接写入未完成，结果待确认，请重连核对")
            fail(error)
            onClosed(error)
        }
        fun abandonWrite(graceMs: Long = 0) {
            val incomplete = synchronized(writeState) {
                abandoned = true
                writing.get() && !written.get()
            }
            val task = writer
            if (incomplete && task != null && graceMs > 0 && !closed) {
                // Navigation cancels a read, not its connection. A frame already in write()
                // still owns the output mutex. Drain that one frame, never retry it or
                // deliver its response. A blocked or failed drain must retire the channel.
                scope.launch {
                    withTimeoutOrNull(graceMs) { task.join() }
                    if (!written.get()) {
                        task.cancel()
                        retireIncompleteWrite()
                    }
                }
            } else {
                task?.cancel()
                if (incomplete) retireIncompleteWrite()
            }
        }
        try {
            val response = try {
                withTimeout(budget) {
                    writer = scope.async {
                        writes.withLock {
                            withContext(Dispatchers.IO) {
                                val frame = (obj("jsonrpc" to "2.0", "id" to id, "method" to method,
                                    "params" to params).toString() + "\n").toByteArray(Charsets.UTF_8)
                                ensureActive()
                                synchronized(writeState) {
                                    if (abandoned) throw CancellationException("请求已取消")
                                    check(!closed) { "连接已关闭" }
                                    writing.set(true)
                                }
                                output.write(frame)
                                output.flush()
                                synchronized(writeState) {
                                    written.set(true)
                                    onDispatched?.invoke(id)
                                }
                            }
                        }
                    }
                    writer!!.await()
                    result.await()
                }
            } catch (e: TimeoutCancellationException) {
                abandonWrite()
                if (!currentCoroutineContext().isActive) throw e
                throw java.io.IOException("请求超时，请检查开发机连接；结果未确认的操作不会自动重试")
            } catch (e: CancellationException) {
                val deadline = currentCoroutineContext()[RecoveryDeadline]
                abandonWrite(minOf(1000L, deadline?.remainingMillis() ?: 0L))
                throw e
            } catch (e: Exception) {
                abandonWrite()
                throw e
            }
            response.optJSONObject("error")?.let {
                val details = if (method == "session/resume") it.optJSONObject("data")?.string("details")?.take(2048) else null
                throw RpcException(it.optInt("code"), it.string("message"), details)
            }
            return response.optJSONObject("result") ?: obj()
        } finally { pending.remove(id); result.cancel() }
    }

    suspend fun initialize(): JSONObject {
        val result = call("initialize", obj(
            "clientInfo" to obj("name" to "codex_remote_android", "title" to "PocketHelm", "version" to "0.3.1"),
            "capabilities" to obj("experimentalApi" to true)))
        write(obj("jsonrpc" to "2.0", "method" to "initialized"))
        return result
    }

    /** Answer a server-initiated request. The id must be echoed back verbatim, including type. */
    suspend fun respond(id: Any, result: JSONObject) = write(obj("jsonrpc" to "2.0", "id" to id, "result" to result))

    override suspend fun writeNotification(method: String, params: JSONObject) =
        write(obj("jsonrpc" to "2.0", "method" to method, "params" to params))

    suspend fun write(message: JSONObject) {
        val budget = minOf(45_000L, currentCoroutineContext()[RecoveryDeadline]?.remainingMillis() ?: 45_000L)
        if (budget <= 0) throw RecoveryTimeout()
        val worker = scope.async {
            writes.withLock {
                withContext(Dispatchers.IO) {
                    ensureActive()
                    check(!closed) { "连接已关闭" }
                    output.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
                    output.flush()
                }
            }
        }
        try {
            withTimeout(budget) { worker.await() }
        } catch (e: Exception) {
            worker.cancel()
            // Notifications / approval responses have no response frame to reconcile
            // here. Retire the uncertain channel rather than reusing a partial write.
            if (!closed) {
                val error = java.io.IOException("连接写入未确认，请重连核对")
                fail(error); onClosed(error)
            }
            if (e is TimeoutCancellationException && currentCoroutineContext().isActive)
                throw java.io.IOException("连接写入超时，请重连核对")
            throw e
        }
    }

    private fun fail(t: Throwable) {
        closed = true
        dispatchQueue.cancel()
        pending.values.forEach { it.result.completeExceptionally(t) }
        pending.clear()
    }
    override fun close() {
        fail(java.io.EOFException("连接已断开"))
        scope.cancel()
        // The transport owner closes streams/sockets, releasing a blocking read.
    }
}

internal fun PendingApproval.patch(items: List<TimelineItem>): TimelineItem? =
    if (kind != "fileChange") null else items.singleOrNull {
        it.kind == "fileChange" && it.id == itemId && (turnId.isBlank() || it.turnId == turnId)
    }

internal val UiState.patchReady: Boolean
    get() = connected && !historyCached && !historyLoading && historyError == null && recoveryPhase != RecoveryPhase.Failed

internal fun PendingApproval.canDecide(decision: String, state: UiState, reviewed: TimelineItem?): Boolean {
    if (!state.connected || decision !in decisions) return false
    if (kind != "fileChange" || decision == "decline" || decision == "cancel") return true
    if (!state.patchReady || state.selected?.id != threadId) return false
    val current = patch(state.items) ?: return false
    return current == reviewed && current.files.isNotEmpty() && current.text.isNotBlank()
}
