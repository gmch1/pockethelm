package com.gmch.codexremote.engines.codex

import com.gmch.codexremote.*
import com.gmch.codexremote.application.PreparedDelivery
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.engines.engineItem
import com.gmch.codexremote.transport.RpcEndpoint
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class CodexSession(override val ref: EngineSessionRef, val native: SessionInfo) : EngineSession {
    override val title get() = native.title
    override val path get() = native.cwd
    override val updatedAtMillis get() = native.updatedAt * 1000
}
internal data class CodexProject(override val origin: EngineOrigin, val path: String) : EngineProject {
    override val nativeId get() = path
    override val title get() = path.substringAfterLast('/')
    override val roots get() = listOf(path)
}
internal data class CodexUserMessageEvidence(val item: TimelineItem, val precedingIds: List<String>, val followingIds: List<String>)
internal data class CodexTurnHead(val id: String, val status: String)
internal data class CodexAttachment(val response: JSONObject, val unmaterialized: Boolean, val session: EngineSessionRef, internal val owner: RpcEndpoint)
internal data class CodexCreated(override val session: CodexSession, val settings: ModelSettings) : EngineCreatedSession
internal class CodexEngineClient(val origin: EngineOrigin, private val rpc: RpcEndpoint,
    private val root: String, private val chunkedFileRead: Boolean = false,
    private val compactHistory: Boolean = false, private val media: MediaLink? = null) {
    init { require(origin.engine == "codex") }
    fun session(id: String) = EngineSessionRef(origin, id)
    private fun validateTarget(session: EngineSessionRef, cursor: HistoryCursor?) {
        require(session.origin == origin) { "会话不属于当前 Codex 连接" }
        require(cursor == null || cursor.session == session) { "历史游标不属于当前会话" }
        require(session.workspacePath.isEmpty() && session.workspaceIdentity.isEmpty()) { "Codex 会话通过原生 ID 定位" }
    }
    fun cursor(token: String?) = token?.takeIf { it.isNotBlank() }?.let { SessionCursor(origin, it) }
    suspend fun sessions(query: SessionQuery = SessionQuery()): SessionPage<CodexSession> {
        require(query.cursor == null || query.cursor.origin == origin) { "列表游标不属于当前 Codex 连接" }
        val page = rpc.call("thread/list", obj("limit" to (query.limit ?: 30), "sortKey" to "updated_at",
            "sortDirection" to "desc", "cursor" to query.cursor?.token,
            "sourceKinds" to JSONArray(listOf("cli", "vscode", "appServer", "exec", "unknown"))))
        return SessionPage(page.optJSONArray("data").objects().map(SessionInfo::parse).map {
            CodexSession(session(it.id), it.withReadState(page.optJSONObject("readStates")?.optJSONObject(it.id)))
        },
            cursor(page.string("nextCursor")))
    }
    /** Search title and body independently. Neither cursor belongs to the main list. */
    suspend fun search(query: String, cursor: SearchCursor?): SearchPage {
        require(query.isNotBlank())
        fun params(token: String?) = obj("searchTerm" to query, "limit" to 30, "sortKey" to "updated_at",
            "sortDirection" to "desc", "cursor" to token,
            "sourceKinds" to JSONArray(listOf("cli", "vscode", "appServer", "exec", "unknown")))
        val hits = linkedMapOf<String, SessionInfo>()
        var titleOnly = false
        var titles: String? = null
        var content: String? = null
        if (cursor == null || cursor.titles != null) {
            val page = rpc.call("thread/list", params(cursor?.titles))
            page.getJSONArray("data").objects().map(SessionInfo::parse).forEach { hits[it.id] = it }
            titles = page.string("nextCursor").takeIf { it.isNotBlank() }
            check(titles == null || titles != cursor?.titles) { "标题搜索游标重复" }
        }
        if (cursor == null || cursor.content != null) {
            try {
                val page = rpc.call("thread/search", params(cursor?.content))
                page.getJSONArray("data").objects().forEach { result ->
                    val row = SessionInfo.parse(result.getJSONObject("thread"))
                    hits[row.id] = row.copy(preview = result.string("snippet").ifBlank { row.preview })
                }
                content = page.string("nextCursor").takeIf { it.isNotBlank() }
                check(content == null || content != cursor?.content) { "正文搜索游标重复" }
            } catch (e: RpcException) {
                if (e.code != -32601) throw e
                titleOnly = true
            }
        }
        return SearchPage(hits.values.toList(),
            if (titles != null || content != null) SearchCursor(titles, content) else null, titleOnly)
    }

    suspend fun archives(cursor: String?): Pair<List<SessionInfo>, String?> {
        val page = rpc.call("thread/list", obj("archived" to true, "cursor" to cursor, "limit" to 30,
            "sourceKinds" to JSONArray(listOf("cli", "vscode", "appServer", "exec", "unknown"))))
        return page.getJSONArray("data").objects().map { SessionInfo.parse(it).copy(archived = true) } to
            page.string("nextCursor").takeIf(String::isNotBlank)
    }

    suspend fun setArchived(id: String, archived: Boolean) {
        require(id.isNotBlank())
        rpc.call(if (archived) "thread/archive" else "thread/unarchive", obj("threadId" to id))
    }

    suspend fun markRead(item: SessionInfo, read: Boolean): JSONObject {
        require(item.readRevision.isNotBlank())
        return rpc.call("thread/readState/update", obj("threadId" to item.id, "expectedRevision" to item.readRevision,
            "operation" to obj("type" to if (read) "read" else "unread"))).getJSONObject("readState")
    }

    suspend fun projects(): ProjectCatalog<CodexProject> {
        // Preserve the configured root, including the filesystem root itself.
        val path = root.trimEnd('/').ifEmpty { if (root.startsWith('/')) "/" else "" }
        val data = rpc.call("fs/readDirectory", obj("path" to path))
        val projects = data.optJSONArray("entries").objects().filter { it.optBoolean("isDirectory") && !it.string("fileName").startsWith('.') }
            .map { CodexProject(origin, path.trimEnd('/') + "/" + it.string("fileName")) }.sortedBy { it.path }
        return ProjectCatalog(projects)
    }
    suspend fun latestTurn(session: EngineSessionRef, timeout: Long = 45_000): CodexTurnHead? {
        validateTarget(session, null)
        val turn = rpc.call("thread/turns/list", obj("threadId" to session.nativeId, "limit" to 1,
            "sortDirection" to "desc", "itemsView" to "notLoaded"), timeout = timeout).optJSONArray("data")?.optJSONObject(0)
        return turn?.let { CodexTurnHead(it.string("id"), it.string("status")) }
    }
    private fun page(session: EngineSessionRef, value: JSONObject) = HistoryPage(session,
        value.optJSONArray("data").objects().mapNotNull { entry -> entry.optJSONObject("item")?.let { raw ->
            val item = TimelineItem.parse(raw)
            item.copy(turnId = entry.string("turnId", item.turnId), timestampMs = messageTimestamp(entry.opt("startedAtMs")).takeIf { it > 0 } ?: item.timestampMs)
        } }.reversed().map { it.engineItem() },
        value.string("nextCursor").takeIf { it.isNotBlank() }?.let { HistoryCursor(session, it) })
    private fun listParams(threadId: String, cursor: String?, limit: Int, sortDirection: String = "desc", turnId: String? = null) =
        obj("threadId" to threadId, "cursor" to cursor, "limit" to limit, "sortDirection" to sortDirection, "turnId" to turnId).apply {
            if (compactHistory) put("pockethelmCompact", true)
        }

    suspend fun history(session: EngineSessionRef, cursor: HistoryCursor? = null, onPage: (suspend (HistoryPage) -> Unit)? = null): HistoryPage =
        history(session, cursor, limit = 100, onPage = onPage)

    suspend fun history(session: EngineSessionRef, cursor: HistoryCursor?, limit: Int,
        onDispatched: ((String) -> Unit)? = null, onPage: (suspend (HistoryPage) -> Unit)? = null): HistoryPage {
        validateTarget(session, cursor)
        // Preserve receive-order snapshot application; do not move this callback to
        // the caller's continuation, which could run after newer streaming events.
        var decoded: HistoryPage? = null
        val result = rpc.call("thread/items/list", listParams(session.nativeId, cursor?.token, limit),
            onDispatched = onDispatched, onResult = if (onPage == null) null else { value ->
                val snapshot = page(session, value); decoded = snapshot; onPage(snapshot)
            })
        return decoded ?: page(session, result)
    }

    private suspend fun readRawItem(thread: String, turnId: String, itemId: String): JSONObject {
        require(turnId.isNotBlank() && itemId.isNotBlank())
        val response = rpc.call("thread/items/read", obj("threadId" to thread, "turnId" to turnId,
            "itemIds" to JSONArray().put(itemId)))
        return response.getJSONArray("data").objects().firstOrNull {
            it.string("turnId") == turnId && it.optJSONObject("item")?.string("id") == itemId
        }?.getJSONObject("item") ?: error("原消息已不可用")
    }

    suspend fun fullItem(thread: String, item: TimelineItem): String {
        if (item.kind == "fileChange") return fullFileChanges(thread, item.turnId, item.id, item).second
        val raw = readRawItem(thread, item.turnId, item.id)
        check(raw.string("type") == item.kind)
        val supported = setOf("agentMessage", "plan", "userMessage", "commandExecution",
            "fileChange", "functionCallOutput", "mcpToolCall", "dynamicToolCall")
        check(item.kind in supported) { "当前内容仅有节选" }
        val text = timelineItemText(item.kind, raw)
        if (item.originalLength > 1) check(text.length >= item.originalLength) { "服务端只提供了部分内容" }
        return text
    }

    suspend fun fullFileChanges(thread: String, turnId: String, itemId: String, preview: TimelineItem? = null): Pair<List<FilePatch>, String> {
        val raw = readRawItem(thread, turnId, itemId)
        check(raw.string("type") == "fileChange")
        val changes = raw.getJSONArray("changes")
        check(!raw.optBoolean("pockethelmTruncated") && changes.length() > 0) { "未取得完整改动" }
        val patches = List(changes.length()) { index ->
            val change = changes.getJSONObject(index)
            check(!change.optBoolean("pockethelmTruncated")) { "文件改动仍被截断" }
            FilePatch(change.getString("path"), change.getString("diff"))
        }
        val text = timelineItemText("fileChange", raw)
        if (preview != null) {
            check(text.length >= preview.originalLength && preview.files.size == patches.size &&
                patches.indices.all { index ->
                    val old = preview.files[index]
                    val full = patches[index]
                    old.path == full.path && when {
                        old.versionOverride.isNotEmpty() -> old.versionOverride == ReviewFile(turnId, itemId, full).version
                        old.localDigest.isNotEmpty() -> old.localDigest == com.gmch.codexremote.data.digestParts(full.diff)
                        else -> !old.truncated && old.diff == full.diff
                    }
                }) { "文件改动版本不一致，请刷新后重新审批" }
        }
        return patches to text
    }

    /** Read-only bounded recovery of exact client IDs outside the loaded history. */
    suspend fun findUserMessages(ref: EngineSessionRef, clientIds: Set<String>, turnId: String = ""): List<CodexUserMessageEvidence> {
        validateTarget(ref, null)
        if (clientIds.isEmpty()) return emptyList()
        val found = linkedMapOf<String, CodexUserMessageEvidence>()
        val newerIds = mutableListOf<String>()
        // The original user message is at the start of its turn, even after thousands
        // of tool rows. A turn hint is never identity evidence: clientId must still match.
        if (turnId.isNotBlank()) {
            val result = rpc.call("thread/items/list", listParams(ref.nativeId, null, 100, "asc", turnId))
            val entries = result.optJSONArray("data").objects()
            val ids = entries.map { it.optJSONObject("item")?.string("id").orEmpty() }
            entries.forEachIndexed { index, entry ->
                val raw = entry.optJSONObject("item") ?: return@forEachIndexed
                if (raw.string("type") == "userMessage" && raw.string("clientId") in clientIds) {
                    val item = TimelineItem.parse(raw)
                    if (item.id.isNotBlank()) found[item.clientId] = CodexUserMessageEvidence(
                        item.copy(turnId = entry.string("turnId", item.turnId), timestampMs = messageTimestamp(entry.opt("startedAtMs")).takeIf { it > 0 } ?: item.timestampMs),
                        ids.take(index), ids.drop(index + 1))
                }
            }
            if (found.keys.containsAll(clientIds)) return found.values.toList()
        }
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(4) {
            val result = rpc.call("thread/items/list", listParams(ref.nativeId, cursor, 100, "desc"))
            val entries = result.optJSONArray("data").objects()
            val pageIds = entries.map { it.optJSONObject("item")?.string("id").orEmpty() }
            entries.forEachIndexed { index, entry ->
                val raw = entry.optJSONObject("item") ?: return@forEachIndexed
                if (raw.string("type") == "userMessage" && raw.string("clientId") in clientIds) {
                    val item = TimelineItem.parse(raw)
                    if (item.id.isNotBlank()) found[item.clientId] = CodexUserMessageEvidence(
                        item.copy(turnId = entry.string("turnId", item.turnId), timestampMs = messageTimestamp(entry.opt("startedAtMs")).takeIf { it > 0 } ?: item.timestampMs),
                        pageIds.drop(index + 1).reversed(), pageIds.take(index) + newerIds)
                }
            }
            newerIds += pageIds
            if (found.keys.containsAll(clientIds)) return found.values.toList()
            cursor = result.string("nextCursor").takeIf { it.isNotBlank() }
            if (cursor == null || !cursors.add(cursor!!)) return found.values.toList()
        }
        return found.values.toList()
    }

    suspend fun choices(): List<EngineChoice> {
        val result = mutableListOf<EngineChoice>(); val seen = mutableSetOf<String>()
        var next: String? = null
        do {
            val page = rpc.call("model/list", obj("limit" to 100, "includeHidden" to false, "cursor" to next))
            page.optJSONArray("data").objects().filter { !it.optBoolean("hidden") }.map(ModelOption::parse).filter { it.id.isNotBlank() }.forEach {
                val model = it
                (model.efforts + listOfNotNull(model.defaultEffort.takeIf(String::isNotBlank))).distinct().ifEmpty { listOf("") }.forEach { level ->
                    result += EngineChoice(origin, model = model.id, level = level, label = model.name + if (level.isBlank()) "" else " · $level")
                }
            }
            next = page.string("nextCursor").ifBlank { null }
            check(next == null || seen.add(next)) { "模型分页游标重复" }
        } while (next != null)
        return result.distinctBy { it.model to it.level }
    }
    private fun checkChoice(choice: EngineChoice?) {
        require(choice == null || choice.origin == origin && choice.provider.isEmpty()) { "模型选择不属于当前引擎" }
    }
    suspend fun attach(ref: EngineSessionRef,
        onSettings: (suspend (ModelSettings) -> Unit)? = null): CodexAttachment {
        validateTarget(ref, null)
        try {
            return CodexAttachment(rpc.call("thread/resume", obj()
                .put("threadId", ref.nativeId).put("excludeTurns", true), onResult = onSettings?.let { apply -> { value -> apply(ModelSettings.parse(value)) } }), false, ref, rpc)
        } catch (e: RpcException) {
            val id = ref.nativeId
            if (e.code != -32600 || e.message != "no rollout found for thread id $id") throw e
            val metadata = rpc.call("thread/read", obj("threadId" to id, "includeTurns" to false)).getJSONObject("thread")
            if (metadata.string("id") != id || metadata.optJSONObject("status")?.string("type") !in setOf("idle", "active")) throw e
            try { latestTurn(ref) }
            catch (history: RpcException) {
                if (history.code == -32600 && history.message == "thread $id is not materialized yet; thread/turns/list is unavailable before first user message")
                    return CodexAttachment(obj("thread" to metadata), true, ref, rpc)
                throw e
            }
            throw e
        }
    }
    suspend fun create(request: EngineCreateRequest, beforeDispatch: suspend () -> Unit = {}): CodexCreated =
        createWithAccess(request, AccessMode.Full, beforeDispatch)

    suspend fun createWithAccess(request: EngineCreateRequest, mode: AccessMode,
        beforeDispatch: suspend () -> Unit = {}): CodexCreated {
        require(request.workspacePath.startsWith('/')) { "请选择项目绝对路径" }
        checkChoice(request.choice)
        beforeDispatch()
        val sandbox = when (mode) {
            AccessMode.Full -> "danger-full-access"
            AccessMode.Read -> "read-only"
            AccessMode.Project -> "workspace-write"
        }
        val data = try { rpc.call("thread/start", obj("approvalPolicy" to mode.approval, "sandbox" to sandbox).put("cwd", request.workspacePath).put("historyMode", "paginated").apply {
            request.choice?.let { put("model", it.model) }
        }) } catch (e: RpcException) { throw EngineRejectedException(e.code.toString(), e.message.orEmpty()) }
        val native = SessionInfo.parse(data.getJSONObject("thread"))
        val ref = session(native.id)
        val title = request.title.trim().take(120).ifBlank { "新会话" }
        try {
            check(data.string("approvalPolicy") == mode.approval && data.optJSONObject("sandbox")?.string("type") == mode.type) {
                "开发机没有确认所选权限"
            }
            rpc.call("thread/name/set", obj("threadId" to ref.nativeId, "name" to title))
            request.choice?.level?.takeIf { it.isNotBlank() }?.let {
                rpc.call("thread/settings/update", obj("threadId" to ref.nativeId, "effort" to it))
            }
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw EngineCreationUnconfirmed(ref, e) }
        return CodexCreated(CodexSession(ref, native.copy(title = title)), ModelSettings.parse(data))
    }
    suspend fun removeQueued(ref: EngineSessionRef, id: String, hostRevision: Long = 0): Boolean {
        validateTarget(ref, null)
        require(id.isNotBlank())
        return rpc.call("thread/queue/delete", obj("threadId" to ref.nativeId, "queuedSubmissionId" to id).apply {
            if (hostRevision > 0) put("hostRevision", hostRevision)
        })
            .getBoolean("deleted")
    }

    suspend fun changeQueue(ref: EngineSessionRef, previous: List<QueuedMessage>, entry: QueuedMessage,
        text: String?, direction: Int, current: () -> Boolean) {
        val raw = queueEntries(ref)
        val fresh = raw.map(QueuedMessage::parse)
        check(fresh == previous && entry in fresh && current()) { "队列已变化，未修改" }
        if (text != null) {
            val source = raw.first { it.string("id") == entry.id }
            val params = obj("threadId" to ref.nativeId, "queuedSubmissionId" to entry.id,
                "input" to editedQueueInput(source, entry, text))
            if (entry.hostRevision > 0) params.put("hostRevision", entry.hostRevision)
            source.optJSONObject("responsesapiClientMetadata")?.let { params.put("responsesapiClientMetadata", it) }
            val result = rpc.call("thread/queue/update", params).getJSONObject("queuedSubmission")
            check(result.string("id") == entry.id) { "修改结果待核对" }
        } else {
            val ids = movedQueueIds(fresh, entry, direction)
            rpc.call("thread/queue/reorder", obj("threadId" to ref.nativeId, "queuedSubmissionIds" to JSONArray(ids)).apply {
                if (entry.hostRevision > 0) put("hostRevisions", JSONObject(previous.associate { it.id to it.hostRevision }))
            })
        }
    }

    suspend fun queue(ref: EngineSessionRef): List<QueuedMessage> = queueEntries(ref).map(QueuedMessage::parse)

    private suspend fun queueEntries(ref: EngineSessionRef): List<JSONObject> {
        validateTarget(ref, null)
        val seen = mutableSetOf<String>()
        val rows = linkedMapOf<String, JSONObject>()
        var cursor: String? = null
        do {
            val result = rpc.call("thread/queue/list",
                obj("threadId" to ref.nativeId, "cursor" to cursor, "limit" to 100))
            result.getJSONArray("data").objects().forEach {
                val id = it.string("id")
                check(id.isNotBlank() && it.string("clientUserMessageId").isNotBlank()) { "队列条目缺少标识" }
                rows[id] = it
            }
            cursor = result.string("nextCursor").ifBlank { null }
            check(cursor == null || seen.add(cursor)) { "队列分页游标重复" }
        } while (cursor != null)
        return rows.values.toList()
    }

    suspend fun inspect(session: EngineSessionRef): EngineSessionSnapshot {
        validateTarget(session, null)
        val attached = attach(session)
        val metadata = SessionInfo.parse(attached.response.getJSONObject("thread"))
        val empty = attached.unmaterialized
        val turn = if (empty) null else latestTurn(session)
        val history = if (empty) HistoryPage(session, emptyList(), null) else history(session)
        val running = when (metadata.runtime) { "active" -> true; "idle" -> false; else -> null }
        val runId = if (running == true && turn?.status == "inProgress") turn.id else ""
        val queue = if (metadata.runtime == "notLoaded" || empty) emptyList() else
            queue(session)
                .map { EngineQueuedMessage(it.id, it.clientId, it.text, it.photos, it.hostRevision, it.hostState) }
        val settings = ModelSettings.parse(attached.response)
        val choice = settings.model?.takeIf { it.isNotBlank() }?.let { EngineChoice(origin, model = it, level = settings.effort.orEmpty()) }
        return EngineSessionSnapshot(session, metadata.title, history, running, runId, runId.isNotBlank(), queue, choice)
    }
    suspend fun send(message: EngineMessage, beforeDispatch: suspend () -> Unit = {}): EngineReceipt {
        validateTarget(message.session, null); checkChoice(message.choice)
        val attached = attach(message.session)
        return sendAttached(message, attached, beforeDispatch)
    }
    /** Reconstruct only PocketHelm-generated upload paths, never arbitrary paths from chat. */
    suspend fun readPhoto(id: String, side: Int = 0): ByteArray? {
        if (!ImagePolicy.isUploadId(id)) return null
        val path = ImagePolicy.codexPath(id)
        if (media != null) return media.bytes(metadata(path), "/tmp", side, null, ImagePolicy.OUTPUT_MAX_BYTES)
        return readImageFile(path)
    }

    suspend fun fileInfo(paths: ReplyImagePaths, absolute: String, image: Boolean): RemoteFile {
        require(if (image) paths.allows(absolute) else paths.allowsFile(absolute)) { "文件不在允许的输出目录" }
        if (chunkedFileRead) {
            val rootDir = paths.rootOf(absolute, image)
            val roots = listOfNotNull(rootDir)
            require(roots.isNotEmpty() && rootDir != "/") { "文件不在允许的输出目录" }
            val data = rpc.call("host/fileInfo", obj(
                "path" to absolute,
                "allowedRoots" to JSONArray(roots)
            ), timeout = 12_000)
            check(data.optBoolean("isFile") && !data.optBoolean("isSymlink", true)) { "文件已移动或不可读取" }
            return RemoteFile(absolute, data.optLong("sizeBytes", -1), data.optLong("modifiedAtMs", 0), data.string("mediaStamp"))
        }
        // Only walk directories from the allowed root down to the file parent so OS-level
        // ancestor symlinks (e.g. /var -> /private/var, /home -> /mnt/home) do not break access,
        // while symlinks inside the allowed root or target itself are still strictly rejected.
        val rootDir = paths.rootOf(absolute, image)
        val parentDir = absolute.substringBeforeLast('/').ifEmpty { "/" }
        val toCheck = buildList {
            if (rootDir != null && rootDir != "/" && (parentDir == rootDir || parentDir.startsWith("$rootDir/"))) {
                add(rootDir)
                val rel = parentDir.removePrefix(rootDir).trimStart('/')
                if (rel.isNotEmpty()) {
                    var cur = rootDir
                    for (part in rel.split('/')) {
                        cur += "/$part"
                        add(cur)
                    }
                }
            } else if (parentDir != "/") {
                var cur = ""
                for (part in parentDir.drop(1).split('/')) {
                    cur += "/$part"
                    add(cur)
                }
            }
        }
        for (dir in toCheck) {
            val metadata = rpc.call("fs/getMetadata", obj("path" to dir), timeout = 8_000)
            check(metadata.optBoolean("isDirectory") && !metadata.optBoolean("isSymlink", true)) { "目录不可用" }
        }
        return metadata(absolute)
    }

    private suspend fun metadata(path: String): RemoteFile {
        val data = rpc.call("fs/getMetadata", obj("path" to path), timeout = 8_000)
        check(data.optBoolean("isFile") && !data.optBoolean("isSymlink", true)) { "文件已移动或不可读取" }
        return RemoteFile(path, data.optLong("sizeBytes", -1), data.optLong("modifiedAtMs", 0))
    }

    suspend fun readReplyImage(paths: ReplyImagePaths, absolute: String): ByteArray? =
        try {
            val file = fileInfo(paths, absolute, true)
            val data = if (chunkedFileRead) readChunkedBytes(paths, file, ImagePolicy.OUTPUT_MAX_BYTES, true)
                else bytes(file, ImagePolicy.OUTPUT_MAX_BYTES)
            val expected = paths.exportDigest(absolute)
            if (data == null || expected == null) data else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val actual = java.security.MessageDigest.getInstance("SHA-256").digest(data)
                data.takeIf { actual.joinToString("") { "%02x".format(it) } == expected }
            }
        }
        catch (_: IllegalArgumentException) { null }
        catch (e: CancellationException) { throw e }
        catch (_: IllegalStateException) { null }

    private suspend fun readImageFile(absolute: String): ByteArray? =
        try {
            val info = metadata(absolute)
            if (info.size !in 1..ImagePolicy.OUTPUT_MAX_BYTES) null
            else bytes(info, ImagePolicy.OUTPUT_MAX_BYTES)
        }
        catch (e: CancellationException) { throw e }
        catch (_: IllegalStateException) { null }

    internal suspend fun bytes(file: RemoteFile, limit: Long): ByteArray? {
        if (file.size !in 0..limit) return null
        if (file.size == 0L) return ByteArray(0)
        val data = rpc.call("fs/readFile", obj("path" to file.path), timeout = 45_000).string("dataBase64")
        if (data.length > ((file.size + 2) / 3) * 4) return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            java.util.Base64.getDecoder().decode(data).takeIf { it.size.toLong() == file.size }
        }
    }

    internal suspend fun readChunkedBytes(paths: ReplyImagePaths, file: RemoteFile, limit: Long, image: Boolean): ByteArray? {
        if (file.size !in 0..limit) return null
        if (file.size == 0L) return ByteArray(0)
        val rootDir = paths.rootOf(file.path, image) ?: return null
        if (rootDir == "/") return null
        if (media != null) return media.bytes(file, rootDir, 0, null, limit)
        val out = java.io.ByteArrayOutputStream(file.size.toInt())
        val roots = JSONArray(listOf(rootDir))
        var offset = 0L
        while (offset < file.size) {
            val chunk = rpc.call("host/readFileChunk", obj(
                "path" to file.path, "offset" to offset, "limit" to CHUNK_BYTES, "allowedRoots" to roots
            ), timeout = 30_000)
            if (!chunk.has("sizeBytes") || chunk.optLong("sizeBytes", -1L) != file.size ||
                !chunk.has("modifiedAtMs") || chunk.optLong("modifiedAtMs", Long.MIN_VALUE) != file.modified) {
                return null
            }
            val decoded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                java.util.Base64.getDecoder().decode(chunk.string("dataBase64"))
            }
            if (decoded.isEmpty()) break
            if (out.size().toLong() + decoded.size > limit) return null
            out.write(decoded)
            offset += decoded.size
            if (chunk.optBoolean("eof")) break
        }
        return out.toByteArray().takeIf { it.size.toLong() == file.size }
    }

    /** Stream file directly to a local file in bounded chunks when host supports it, keeping heap flat. */
    suspend fun downloadToFile(paths: ReplyImagePaths, file: RemoteFile, target: java.io.File, limit: Long, image: Boolean) {
        require(file.size in 0..limit) { "文件超过大小限制" }
        if (file.size == 0L) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { target.writeBytes(ByteArray(0)) }
            return
        }
        if (!chunkedFileRead) {
            val data = bytes(file, limit) ?: error("文件超限或内容已变化")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { target.writeBytes(data) }
            return
        }
        val rootDir = paths.rootOf(file.path, image)
        require(rootDir != null && rootDir != "/") { "文件不在允许的输出目录" }
        val roots = JSONArray(listOf(rootDir))
        var offset = 0L
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            java.io.FileOutputStream(target).use { out ->
                if (media != null) {
                    media.read(file, rootDir, 0, null, limit, out)
                    out.fd.sync()
                    return@withContext
                }
                while (true) {
                    val chunk = rpc.call("host/readFileChunk", obj(
                        "path" to file.path, "offset" to offset, "limit" to CHUNK_BYTES, "allowedRoots" to roots
                    ), timeout = 30_000)
                    check(chunk.has("sizeBytes") && chunk.optLong("sizeBytes", -1L) == file.size &&
                        chunk.has("modifiedAtMs") && chunk.optLong("modifiedAtMs", Long.MIN_VALUE) == file.modified) { "文件已更新，请重新打开" }
                    val decoded = java.util.Base64.getDecoder().decode(chunk.string("dataBase64"))
                    if (decoded.isEmpty()) break
                    offset += decoded.size
                    check(offset <= limit) { "文件超过大小限制" }
                    out.write(decoded)
                    if (chunk.optBoolean("eof")) break
                }
                check(offset == file.size) { "文件已更新，请重新打开" }
                out.fd.sync()
            }
        }
    }

    companion object {
        private const val CHUNK_BYTES = 32 * 1024L
    }

    suspend fun upload(image: ChatAttachment): String {
        val path = ImagePolicy.codexPath(image.id)
        if (media != null) {
            media.upload(image, path)
            return path
        }
        val encoded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            java.util.Base64.getEncoder().encodeToString(image.data)
        }
        rpc.call("fs/writeFile", obj("path" to path, "dataBase64" to encoded))
        return path
    }

    private fun validateAttachment(attached: CodexAttachment, intent: MessageDelivery, turn: String): SessionInfo {
        val ref = attached.session
        require(attached.owner === rpc && ref.origin == origin)
        val metadata = SessionInfo.parse(attached.response.getJSONObject("thread"))
        require(metadata.id == ref.nativeId) { "恢复目标与发送会话不一致" }
        if (attached.unmaterialized) check(metadata.runtime == "idle") { "会话正在初始化，请稍后刷新再发送；草稿已保留" }
        validateCodexIntent(intent, metadata, turn)
        return metadata
    }

    fun delivery(attached: CodexAttachment): PreparedDelivery = object : PreparedDelivery {
        override val ref = attached.session
        override fun validate(intent: MessageDelivery, turn: String) {
            validateAttachment(attached, intent, turn)
        }
        override suspend fun upload(image: ChatAttachment) = this@CodexEngineClient.upload(image)
        override suspend fun submit(message: EngineMessage, beforeDispatch: suspend () -> Unit) =
            sendAttached(message, attached, beforeDispatch)
    }

    suspend fun sendAttached(message: EngineMessage, attached: CodexAttachment, beforeDispatch: suspend () -> Unit): EngineReceipt {
        validateTarget(message.session, null); checkChoice(message.choice)
        require(attached.owner === rpc && attached.session == message.session) { "会话连接已变化，请重新准备发送" }
        require(message.commandId.isNotBlank() && (message.text.isNotBlank() || message.attachments.isNotEmpty())) { "请输入消息或添加图片" }
        val metadata = validateAttachment(attached, message.delivery, message.expectedRunId)
        val steering = message.delivery == MessageDelivery.Steer
        val paths = message.attachments.map {
            require(it.session == message.session && it.reference.matches(Regex("/tmp/pockethelm-img-[A-Za-z0-9_-]+\\.jpg"))) { "图片引用不属于当前会话" }
            it.reference
        }
        if (metadata.runtime == "active" && message.choice != null) {
            val settings = ModelSettings.parse(attached.response)
            require(settings.model == message.choice.model && (message.choice.level.isBlank() || settings.effort == message.choice.level)) { "执行期间请先核对模型设置" }
        }
        val params = obj("threadId" to message.session.nativeId, "clientUserMessageId" to message.commandId,
            "input" to messageInput(message.text, paths))
        val delivery = when (message.delivery) {
            MessageDelivery.Start -> ReceiptDelivery.Accepted
            MessageDelivery.Queue -> ReceiptDelivery.Queued
            MessageDelivery.Steer -> ReceiptDelivery.Steered
            MessageDelivery.Auto -> if (metadata.runtime == "active") ReceiptDelivery.Queued else ReceiptDelivery.Accepted
        }
        beforeDispatch()
        val response = try {
            when (delivery) {
                ReceiptDelivery.Steered -> rpc.call("turn/steer", params.put("expectedTurnId", message.expectedRunId))
                ReceiptDelivery.Queued -> rpc.call("thread/queue/add", params)
                ReceiptDelivery.Accepted -> rpc.call("turn/start", params.apply {
                    message.choice?.let { put("model", it.model); if (it.level.isNotBlank()) put("effort", it.level) }
                })
            }
        } catch (e: RpcException) {
            val reason = e.message.orEmpty()
            val stale = steering && (reason.contains("expected active turn id") || reason.contains("no active turn", ignoreCase = true))
            throw EngineRejectedException(e.code.toString(),
                if (stale) "当前回合已变化，补充未发送，草稿已保留" else reason)
        }
        if (steering) check(response.string("turnId") == message.expectedRunId) {
            "补充消息的回执与当前回合不一致，请核对发送结果"
        }
        val turn = response.optJSONObject("turn")?.takeIf { it.string("status") == "inProgress" }
        if (message.delivery == MessageDelivery.Start) {
            check(!turn?.string("id").isNullOrBlank()) { "未确认新任务是否开始，请核对会话，勿重复发送" }
        }
        val queued = response.optJSONObject("queuedSubmission")?.let(QueuedMessage::parse)
            ?.takeIf { it.id.isNotBlank() && it.clientId == message.commandId }
            ?.let { EngineQueuedMessage(it.id, it.clientId, it.text, it.photos, it.hostRevision, it.hostState) }
        if (delivery == ReceiptDelivery.Queued) {
            // A duplicate already handed to Codex may return only the original queue ID.
            // Never clear a draft on an empty reply or another submission's receipt.
            val id = response.string("queuedSubmissionId")
            check(if (response.has("queuedSubmission")) queued != null && (id.isBlank() || id == queued.id)
                else id.isNotBlank()) { "还没确认是否排队成功，请先查看待发消息。" }
        }
        return EngineReceipt(message.commandId, delivery, message.session, turn?.string("id").orEmpty(), queued)
    }
    suspend fun interrupt(session: EngineSessionRef, runId: String, commandId: String) {
        validateTarget(session, null); require(runId.isNotBlank()) { "执行轮次尚未同步，请刷新后重试" }
        try { rpc.call("turn/interrupt", obj("threadId" to session.nativeId, "turnId" to runId)) }
        catch (e: RpcException) { throw EngineRejectedException(e.code.toString(), e.message.orEmpty()) }
    }
    suspend fun rename(session: EngineSessionRef, title: String) {
        validateTarget(session, null); require(title.isNotBlank())
        rpc.call("thread/name/set", obj("threadId" to session.nativeId, "name" to title.trim().take(120)))
    }

}
