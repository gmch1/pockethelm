package com.gmch.codexremote.application

import com.gmch.codexremote.*
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.contract.HistoryCursor
import com.gmch.codexremote.engines.presentationItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** One read path for open, reconnect, manual refresh and post-ACK refresh. Network
 * waits run in cancellable lanes. The main dispatcher serializes mutations only. */
internal class CodexThreadSync(
    private val scope: CoroutineScope,
    private val mutable: MutableStateFlow<UiState>,
    private val workspace: CodexWorkspace,
    private val recovery: SessionRecovery,
    private val outgoingLedger: OutgoingLedger,
    private val transport: () -> RpcClient?,
    private val sessionClient: (RpcClient) -> CodexEngineClient,
    private val generation: () -> Int,
    private val selection: () -> Int,
    private val acceptSettings: (String, ModelSettings) -> Unit,
    private val reconcilePending: suspend (String, Set<String>) -> Unit,
) {
    private val epoch get() = generation()
    private val selectionVersion get() = selection()
    private fun client() = checkNotNull(transport()) { "请先连接开发机" }
    private val outgoingBySession get() = outgoingLedger.records
    private val timeline get() = workspace.thread(checkNotNull(mutable.value.selected).id).items
    private var paintJob: Job? = null
    private var prefetched: RequestScope? = null
    private val statusRevisions = mutableMapOf<String, Long>()
    private val turnRevisions = mutableMapOf<String, Long>()
    fun turnRevision(id: String) = turnRevisions[id] ?: 0L
    private fun fail(t: Throwable) { mutable.update { it.copy(error = t.message ?: "会话同步失败") } }
    fun reset() {
        paintJob?.cancel()
        paintJob = null
        statusRevisions.clear()
        turnRevisions.clear()
    }

    // Only the first history of an empty session reports inline loading; refreshing an
    // already-loaded session keeps its messages visible instead of flashing a spinner.
    suspend fun loadThreadGuarded(id: String) {
        val scope = RequestScope(epoch, selectionVersion, id)
        if (mutable.value.selected?.id == id && mutable.value.items.isEmpty())
            mutable.update { it.copy(historyLoading = true, historyError = null) }
        try {
            loadThread(id)
        } catch (e: CancellationException) { throw e } catch (t: Throwable) {
            if (scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) && mutable.value.items.isEmpty())
                mutable.update { it.copy(historyLoading = false, historyError = t.message ?: "加载会话内容失败") }
            throw t
        }
    }
    private suspend fun loadThread(id: String) {
        val version = selectionVersion
        val generation = epoch
        fun stage(label: String) {
            if (generation == epoch && version == selectionVersion && mutable.value.selected?.id == id)
                mutable.update { it.copy(historyStage = label) }
        }
        val buffer = workspace.thread(id)
        val turnStamp = buffer.revision
        val baseline = buffer.items.toMap()
        val statusRevision = statusRevisions[id] ?: 0L
        val turnRevision = turnRevisions[id] ?: 0L
        val connection = client()
        val reply = connection.call("thread/read", obj("threadId" to id, "includeTurns" to false))
        val metadata = reply.getJSONObject("thread")
        var session = SessionInfo.parse(metadata).withReadState(reply.optJSONObject("readState"))
        check(session.id == id) { "收到其他会话的历史信息" }
        // Subscribe to a thread already owned by this daemon. Merely viewing a disk-only thread never starts another engine.
        val reader = sessionClient(connection)
        val ref = reader.session(id)
        if (session.runtime != "notLoaded") stage("同步运行状态")
        val attachment = if (session.runtime == "notLoaded") null else reader.attach(ref) { settings ->
            withContext(Dispatchers.Main) {
                if (generation == epoch && version == selectionVersion && mutable.value.selected?.id == id)
                    acceptSettings(id, settings)
            }
        }
        if (generation != epoch || version != selectionVersion || mutable.value.selected?.id != id) return
        if (mutable.value.useHost || session.runtime != "notLoaded" && attachment?.unmaterialized != true) refreshQueue(id)
        if (attachment?.unmaterialized == true) {
            if (generation != epoch || version != selectionVersion || mutable.value.selected?.id != id) return
            val live = mutable.value.selected!!
            val empty = SessionInfo.parse(attachment.response.getJSONObject("thread"))
            val updated = if ((statusRevisions[id] ?: 0L) == statusRevision) empty else empty.copy(
                runtime = live.runtime, lastTurnStatus = live.lastTurnStatus, activeTurnId = live.activeTurnId)
            mutable.update { it.copy(selected = updated, items = timeline.values.toList(), historyCursor = null,
                historyLoading = false, historyError = null, historyCached = false,
                modelSettings = it.modelSettings ?: ModelSettings.metadata(metadata), lastSync = System.currentTimeMillis()) }
            reconcilePending(id, emptySet()); reconcileOutgoing(id)
            return
        }
        if (session.runtime == "notLoaded" && generation == epoch && version == selectionVersion && mutable.value.selected?.id == id)
            mutable.update { it.copy(modelSettings = ModelSettings.metadata(metadata)) }
        if (generation != epoch || version != selectionVersion || mutable.value.selected?.id != id) return
        stage("同步消息与回合")
        // History can paint before the turn probe completes. Keep control state
        // gated until both replies have been reconciled against live events.
        var windowReset = false
        val latest = coroutineScope {
            // The RPC writer runs on a separate dispatcher. Order the frames,
            // not the replies, so a serial peer cannot hold history behind the probe.
            val dispatched = CompletableDeferred<Unit>()
            val history = async {
                val coldOpen = buffer.items.isEmpty() && !buffer.hasOlderPages
                reader.history(ref, cursor = null, limit = if (coldOpen) 20 else 100,
                    onDispatched = { dispatched.complete(Unit) }, onPage = { snapshot ->
                    withContext(Dispatchers.Main) {
                        if (generation == epoch && mutable.value.selected?.id == id && version == selectionVersion) {
                            if (buffer.latest(snapshot.items.map { it.presentationItem() }, snapshot.next?.token, baseline)) {
                                windowReset = true
                            }
                            mutable.update { it.copy(items = buffer.items.values.toList(), historyCursor = buffer.cursor) }
                        }
                    }
                })
                stage("核对当前回合")
            }
            history.invokeOnCompletion { cause ->
                if (cause != null) dispatched.completeExceptionally(cause) else dispatched.complete(Unit)
            }
            dispatched.await()
            var latest = reader.latestTurn(ref)
            if ((session.runtime == "active") != (latest?.status == "inProgress") &&
                generation == epoch && version == selectionVersion && buffer.revision == turnStamp) {
                // The two reads can straddle a turn boundary. Recheck once before
                // granting controls. A stale idle flag is not evidence of completion.
                val fresh = connection.call("thread/read", obj("threadId" to id, "includeTurns" to false))
                session = SessionInfo.parse(fresh.getJSONObject("thread")).withReadState(fresh.optJSONObject("readState"))
                check(session.id == id) { "会话已变化，请刷新" }
                if (session.runtime == "active" && attachment == null) {
                    reader.attach(ref)
                    refreshQueue(id)
                }
                latest = reader.latestTurn(ref)
            }
            if (!history.isCompleted) stage("读取历史消息")
            history.await()
            latest
        }
        if (windowReset) prefetched = null
        if (generation != epoch || mutable.value.selected?.id != id || version != selectionVersion) return
        var updated = session.copy(model = mutable.value.modelSettings?.model ?: session.model, lastTurnStatus = latest?.status.orEmpty(),
            activeTurnId = if (session.runtime == "active" && latest?.status == "inProgress") latest.id else "")
        if ((statusRevisions[id] ?: 0L) != statusRevision) {
            // A completion/next-turn event may arrive while history is being paged in.
            mutable.value.selected?.let { liveStatus ->
                updated = updated.copy(runtime = liveStatus.runtime, activeFlags = liveStatus.activeFlags)
                if ((turnRevisions[id] ?: 0L) != turnRevision) updated = updated.copy(
                    lastTurnStatus = liveStatus.lastTurnStatus, activeTurnId = liveStatus.activeTurnId)
                else if (liveStatus.runtime != "active") updated = updated.copy(activeTurnId = "")
            }
        }
        val mismatch = latest?.status == "inProgress" && updated.runtime != "active"
        if (mismatch && buffer.revision == turnStamp && (statusRevisions[id] ?: 0L) == statusRevision) {
            updated = updated.copy(runtime = "active", activeTurnId = "", canAcceptDirectInput = false)
        }
        if (!buffer.restore(latest?.id.orEmpty(), latest?.status.orEmpty(), turnStamp)) {
            val live = mutable.value.selected ?: return
            updated = updated.copy(runtime = live.runtime, activeFlags = live.activeFlags,
                activeTurnId = live.activeTurnId, lastTurnStatus = live.lastTurnStatus)
        }
        updated = updated.copy(archived = mutable.value.selected?.archived == true)
        mutable.update { it.copy(selected = updated, items = buffer.items.values.toList(),
            diff = buffer.diff, previousDiffs = buffer.previousDiffs, stopping = buffer.stopping != null,
            historyLoading = false, historyError = null, historyCached = false,
            sessions = it.sessions.map { old -> if (old.id == id) updated else old }, lastSync = System.currentTimeMillis()) }
        // Queue reads are independently retryable. Exact history evidence stands on its own.
        reconcilePending(id, emptySet())
        if (generation != epoch || version != selectionVersion) return
        reconcileOutgoing(id)
        recoverReceiptsForTurn(id, latest?.id.orEmpty())
        val request = RequestScope(generation, version, id)
        if (request != prefetched && request.appliesTo(epoch, selectionVersion, mutable.value.selected?.id)) {
            prefetched = request
            moreHistory(opening = true)
        }
    }

    fun moreHistory(opening: Boolean = false): Job? {
        val state = mutable.value
        val id = state.selected?.id ?: return null
        if (!state.connected || state.historyCached || state.historyCursor == null) return null
        val request = RequestScope(epoch, selectionVersion, id)
        val buffer = workspace.thread(id)
        val window = if (opening) HistoryWindow.opening(buffer.items.values) else HistoryWindow.earlier()
        if (!window.needsPage) return null
        fun current() = request.appliesTo(epoch, selectionVersion, mutable.value.selected?.id)
        // Coalesce both the timeline and question picker, even as the cursor advances.
        return recovery.launch("older", RecoveryTarget(state.profile.resumeIdentity, "codex",
            epoch, "older:$id", selectionVersion), ::current,
            started = { mutable.update { it.copy(olderLoading = true, olderFailed = false) } },
            failed = { mutable.update { it.copy(olderFailed = true) } },
            finished = { mutable.update { it.copy(olderLoading = false) } }) {
            val reader = sessionClient(client())
            val ref = reader.session(id)
            while (current() && window.needsPage) {
                val cursor = mutable.value.historyCursor ?: break
                val result = withContext(Dispatchers.Default) { reader.history(ref, HistoryCursor(ref, cursor)) }
                if (!current() || mutable.value.historyCursor != cursor) return@launch
                val added = buffer.prepend(cursor, result.items.map { it.presentationItem() }, result.next?.token)
                window.accept(added)
                mutable.update { it.copy(items = buffer.items.values.toList(), historyCursor = buffer.cursor) }
                if (added.any { it.kind == "userMessage" }) {
                    reconcilePending(id, emptySet())
                    if (current()) reconcileOutgoing(id)
                }
            }
        }
    }

    fun retryQueue() { mutable.value.selected?.id?.let(::refreshQueue) }

    private var queueDirty = false

    fun refreshQueue(id: String) {
        if (!mutable.value.connected || mutable.value.selected?.id != id) return
        val guard = RequestScope(epoch, selectionVersion, id)
        val buffer = workspace.thread(id)
        queueDirty = true
        fun current() = guard.appliesTo(epoch, selectionVersion, mutable.value.selected?.id)
        recovery.launch("queue", RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            "queue:$id", selectionVersion), ::current,
            failed = { e -> mutable.update { it.copy(queueError = e.message ?: "队列读取失败") } }) {
            val adapter = sessionClient(client())
            while (current() && queueDirty) {
                queueDirty = false
                val stamp = buffer.beginQueueRead()
                val rows = adapter.queue(adapter.session(id))
                if (!current() || queueDirty || !buffer.applyQueue(stamp, rows)) continue
                mutable.update { it.withQueueSnapshot(rows) }
                reconcilePending(id, emptySet())
                if (current()) reconcileOutgoing(id)
            }
        }
    }

    /** Drops bubbles whose real userMessage (or queue entry) has arrived under the same id. */
    private fun reconcileOutgoing(id: String) {
        if (mutable.value.selected?.id != id) return
        val key = OutgoingKey(mutable.value.profile.identity, id)
        if (mutable.value.handoffs.isNotEmpty()) mutable.update { it.withQueueSnapshot(it.queue) }
        val list = outgoingBySession[key] ?: return
        if (list.isEmpty()) return
        val itemIds = timeline.values.filter { it.kind == "userMessage" }
            .map { it.clientId }.filter { it.isNotBlank() }.toSet()
        val queueIds = mutable.value.queue.map { it.clientId }.filter { it.isNotBlank() }.toSet()
        val formalIds = timeline.values.filter { it.kind == "userMessage" }.map { it.id }.toSet()
        list.filter { it.confirmedItem?.id in formalIds }.map { it.clientId }.forEach { outgoingLedger.remove(key, it) }
        outgoingLedger.reconcile(key, itemIds, queueIds)
    }

    fun recoverReceipts(id: String) = recoverReceiptsForTurn(id, mutable.value.selected?.activeTurnId.orEmpty())

    private fun recoverReceiptsForTurn(id: String, turnId: String) {
        if (!mutable.value.connected || !mutable.value.foreground || mutable.value.selected?.id != id) return
        val key = OutgoingKey(mutable.value.profile.identity, id)
        val ids = outgoingBySession[key].orEmpty().filter {
            it.confirmedItem == null && (it.state in setOf(OutgoingState.ACCEPTED, OutgoingState.UNCERTAIN, OutgoingState.QUEUED) ||
                (it.state == OutgoingState.SENDING && it.clientId == mutable.value.uncertain?.string("clientId")))
        }.map { it.clientId }.filter { it.isNotBlank() }.toSet()
        if (ids.isEmpty()) return
        val connection = client()
        val scope = RequestScope(epoch, selectionVersion, id)
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            "receipt:$id:$turnId:${ids.sorted().joinToString()}", selectionVersion)
        recovery.launch("receipt", target,
            { scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) && transport() === connection },
            failed = { /* Keep the honest receipt on read failure; no send/retry side effect. */ }) {
            val reader = sessionClient(connection)
            val found = withTimeoutOrNull(20_000) {
                withContext(RecoveryDeadline(System.nanoTime() + 20_000_000_000L)) {
                    reader.findUserMessages(reader.session(id), ids, turnId)
                }
            } ?: return@launch
            if (!scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) || transport() !== connection) return@launch
            // Persist reconciliation before marking the in-memory overlay confirmed;
            // a storage failure must remain eligible for a later retry.
            reconcilePending(id, found.map { it.item.clientId }.toSet())
            if (!scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) || transport() !== connection) return@launch
            found.forEach { evidence ->
                val item = evidence.item
                timeline[item.id]?.takeIf { it.kind == "userMessage" }?.let { current ->
                    timeline[item.id] = current.copy(clientId = item.clientId,
                        timestampMs = current.timestampMs.takeIf { it > 0 } ?: item.timestampMs)
                }
                val keys = timeline.keys.toList()
                val newer = evidence.followingIds.toSet()
                val next = keys.indexOfFirst { it in newer }
                val before = evidence.precedingIds.filter { it in timeline }
                outgoingLedger.update(key, item.clientId) { record -> record.copy(state = OutgoingState.ACCEPTED, confirmedItem = item,
                    precedingItemIds = when { next >= 0 -> keys.take(next).takeLast(32)
                        before.isNotEmpty() -> before.takeLast(32)
                        keys.isEmpty() -> emptyList()
                        else -> record.precedingItemIds }) }
            }
            if (found.isNotEmpty()) mutable.update { it.copy(items = timeline.values.toList()) }
            reconcileOutgoing(id)
        }
    }

    fun event(method: String, threadId: String, p: JSONObject) {
        if (method == "thread/status/changed") {
            statusRevisions[threadId] = (statusRevisions[threadId] ?: 0L) + 1L
            val runtime = p.optJSONObject("status")?.string("type") ?: return
            val flags = p.optJSONObject("status")?.optJSONArray("activeFlags").strings().toSet()
            fun changed(s: SessionInfo) = if (s.id == threadId) s.copy(runtime = runtime, activeFlags = flags,
                activeTurnId = if (runtime == "active") s.activeTurnId else "") else s
            mutable.update { it.copy(sessions = it.sessions.map(::changed), selected = it.selected?.let(::changed)) }
        }
        if (threadId.isBlank()) return
        if (method == "turn/started" || method == "turn/completed") {
            val turn = p.optJSONObject("turn") ?: return
            val id = turn.string("id")
            if (!acceptTurn(threadId, id, turn.string("status"))) return
            if (threadId == mutable.value.selected?.id) {
                turn.optJSONObject("error")?.let { error -> mutable.update { it.copy(error = error.string("message")) } }
                if (method == "turn/completed") recoverReceiptsForTurn(threadId, id)
            }
            return
        }
        val selected = mutable.value.selected?.id == threadId
        val buffer = if (selected) workspace.thread(threadId) else workspace.known(threadId) ?: return
        when (method) {
            "item/started", "item/completed" -> p.optJSONObject("item")?.let {
                val parsed = TimelineItem.parse(it)
                val raw = if (parsed.status.isBlank() && parsed.kind in setOf("contextCompaction", "webSearch"))
                    parsed.copy(status = if (method == "item/completed") "completed" else "inProgress") else parsed
                val entry = raw.copy(turnId = p.string("turnId"), timestampMs = messageTimestamp(p.opt("startedAtMs")).takeIf { ts -> ts > 0 } ?: raw.timestampMs)
                val key = OutgoingKey(mutable.value.profile.identity, threadId)
                val receipt = outgoingBySession[key]?.find { row ->
                    row.clientId == entry.clientId && row.state != OutgoingState.QUEUED
                }
                buffer.item(entry, receipt?.precedingItemIds)
                if (selected) paint()
            }
            "item/fileChange/outputDelta", "item/mcpToolCall/progress", "item/reasoning/summaryTextDelta",
            "item/reasoning/summaryPartAdded" -> {
                val kind = when {
                    method.contains("fileChange") -> "fileChange"
                    method.contains("mcpToolCall") -> "mcpToolCall"
                    else -> "reasoning"
                }
                val text = when {
                    method.endsWith("progress") -> "\n" + p.string("message")
                    method.endsWith("PartAdded") -> "\n"
                    else -> p.string("delta")
                }
                buffer.delta(p.string("itemId"), kind, text, p.string("turnId"))
                if (selected) paint()
            }
            "item/agentMessage/delta", "item/commandExecution/outputDelta", "item/plan/delta" -> {
                val kind = if (method.contains("commandExecution")) "commandExecution"
                    else if (method.contains("plan")) "plan" else "agentMessage"
                buffer.delta(p.string("itemId"), kind, p.string("delta"), p.string("turnId"))
                if (selected) paint()
            }
            "turn/diff/updated" -> {
                buffer.changed(p.string("turnId"), p.string("diff"))
                if (selected) mutable.update { it.copy(diff = buffer.diff, previousDiffs = buffer.previousDiffs) }
            }
            "thread/queue/changed" -> if (selected) refreshQueue(threadId) else buffer.invalidateQueue()
        }
    }

    fun acceptTurn(threadId: String, id: String, status: String): Boolean {
        val buffer = workspace.thread(threadId)
        if (status !in setOf("inProgress", "completed", "failed", "interrupted")) return false
        val active = status == "inProgress"
        if (!active) mutable.update { state -> state.copy(
            approvals = state.approvals.filterNot { it.threadId == threadId && it.turnId == id },
            prompts = state.prompts.filterNot { it.threadId == threadId && it.turnId == id }) }
        if (!(if (active) buffer.started(id) else buffer.finished(id))) return false
        statusRevisions[threadId] = (statusRevisions[threadId] ?: 0L) + 1
        turnRevisions[threadId] = (turnRevisions[threadId] ?: 0L) + 1
        fun updated(s: SessionInfo) = if (s.id != threadId) s else s.copy(
            runtime = if (active) "active" else "idle", lastTurnStatus = status, activeTurnId = if (active) id else "",
            activeFlags = if (active && s.activeTurnId == id) s.activeFlags else emptySet())
        mutable.update { state ->
            val next = state.copy(sessions = state.sessions.map(::updated), selected = state.selected?.let(::updated))
            if (state.selected?.id != threadId) next else next.copy(
                stopping = buffer.stopping != null, diff = buffer.diff, previousDiffs = buffer.previousDiffs)
        }
        return true
    }

    private fun paint() {
        if (paintJob?.isActive == true) return
        paintJob = scope.launch {
            delay(70)
            // Let subsequent deltas schedule the next frame even during local receipt I/O.
            paintJob = null
            val id = mutable.value.selected?.id ?: return@launch
            mutable.update { it.copy(items = workspace.thread(id).items.values.toList()) }
            try {
                reconcilePending(id, emptySet())
                reconcileOutgoing(id)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (mutable.value.selected?.id == id) fail(e) }
        }
    }
}
