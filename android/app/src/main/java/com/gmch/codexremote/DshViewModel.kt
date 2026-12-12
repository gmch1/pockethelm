package com.gmch.codexremote

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gmch.codexremote.app.EnvironmentStore
import com.gmch.codexremote.application.OutgoingLedger
import com.gmch.codexremote.data.ConversationCache
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.engines.dsh.DshConfigOption
import com.gmch.codexremote.engines.dsh.DshConfigOptions
import com.gmch.codexremote.engines.dsh.DshEngineClient
import com.gmch.codexremote.engines.dsh.dshTitle
import com.gmch.codexremote.engines.dsh.DshOpenSession
import com.gmch.codexremote.engines.dsh.DshOutbox
import com.gmch.codexremote.engines.dsh.DshPermissionRequest
import com.gmch.codexremote.engines.dsh.DshQueuedItem
import com.gmch.codexremote.engines.dsh.DshTurnResult
import com.gmch.codexremote.engines.dsh.DshTurnState
import com.gmch.codexremote.engines.dsh.permissionCancelled
import com.gmch.codexremote.engines.dsh.permissionSelected
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Public list row: id + cwd is the entire server-side summary. */
data class DshSessionRow(val id: String, val cwd: String) {
    val title get() = dshTitle(cwd, id)
}

enum class DshSessionPhase { Restoring, Ready, Closing, Failed }

data class DshSessionLink(val session: DshOpenSession, val phase: DshSessionPhase,
    val problem: DshOpenProblem? = null)

data class DshState(
    val recoveryPhase: RecoveryPhase = RecoveryPhase.Cached,
    val challenge: HostChallenge? = null,
    val connected: Boolean = false, val busy: Boolean = false, val error: String? = null,
    // The list cursor stays an opaque server token (base64url keyset) — never decoded.
    val sessions: List<DshSessionRow> = emptyList(), val sessionCursor: String? = null,
    val sessionsFresh: Boolean = false,
    val links: Map<String, DshSessionLink> = emptyMap(),
    val runningCommands: Map<String, String> = emptyMap(),
    val stoppingCommands: Set<String> = emptySet(),
    val selected: DshOpenSession? = null,
    val items: List<TimelineItem> = emptyList(),
    // dsh never replays history: this orientation hint shows on resumed sessions until dismissed.
    val historyHint: Boolean = false,
    val sending: Boolean = false,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val queue: List<QueuedMessage> = emptyList(),
    val config: List<DshConfigOption> = emptyList(), val configBusy: Boolean = false,
    val permission: DshPermissionRequest? = null,
    val permissions: List<DshPermissionRequest> = emptyList(),
    val draft: String = "", val notice: String = "",
    // Sessions holding never-dispatched local queue items (open-session-only auto-continue).
    val queuedSessions: Set<String> = emptySet(),
    val agentVersion: String = "",
    // Recorded from initialize only; the composer entry stays hidden in P1 (send is phase 2).
    val imagePrompt: Boolean = false,
) {
    val runningSessions get() = runningCommands.keys
    val promptInFlight get() = selected?.id in runningSessions
    val selectedPhase get() = links[selected?.id]?.phase
    val sessionReady get() = connected && selectedPhase == DshSessionPhase.Ready

    // ACP omits sessions owned by this process. A remote page is never the entire directory.
    val visibleSessions get() = (links.values.filter { it.problem == null }.map { DshSessionRow(it.session.id, it.session.cwd) } + sessions)
        .distinctBy { it.id }
}

/**
 * dsh (DeepSeek Harness, ACP profile) engine ViewModel: no polling (updates are pushed), no quota, no rename,
 * no browser, no attachments. Send goes through [DshOutbox] (same-session serial,
 * cross-session concurrent) and the two-phase adapter; nothing is ever auto-replayed.
 */
class DshViewModel(app: Application) : AndroidViewModel(app) {
    private val environmentStore = EnvironmentStore.forApp(app)
    private val vault = environmentStore.vault
    private val windows = ConversationCache(app, vault, "dsh")
    private var appliedEnvironmentRevision = -1L
    internal val environmentRevision get() = appliedEnvironmentRevision
    internal val connectionRevision get() = generation.toLong()
    private val mutable = MutableStateFlow(DshState())
    val state = mutable.asStateFlow()
    var active = false
        private set
    private var visible = false
    private var transport: SshTransport? = null
    private var retiringTransport: SshTransport? = null
    private var rpc: RpcClient? = null
    private var engine: DshEngineClient? = null
    private var connectionScope: CoroutineScope? = null
    private var job: Job? = null
    private var backgroundJob: Job? = null
    private var listJob: Job? = null
    private var listRevision = 0L
    private var generation = 0
    private var profile: ConnectionProfile? = null
    private var manuallyDisconnected = false
    // Connection-owned state; all reads, events and outcomes are serialized on Main.
    private val sessionConfigs = mutableMapOf<String, List<DshConfigOption>>()
    private val pendingPermissions = linkedMapOf<String, DshPermissionRequest>()
    private val permissionWrites = mutableSetOf<String>()
    private val projections = LinkedHashMap<String, com.gmch.codexremote.engines.dsh.AcpProjection>()
    private val outbox = DshOutbox()
    private val outgoingLedger = OutgoingLedger(::publishOutgoing)
    private val outgoingBySession = outgoingLedger.records

    init {
        runCatching { environmentStore.refresh() }.getOrNull()?.let {
            profile = it.profile.takeIf { _ -> it.saved }
            appliedEnvironmentRevision = it.revision
        }
    }

    private fun key(type: String, id: String = "") = "dsh:$type:${profile?.identity}:$id"
    internal fun webAddress(environment: String): String = runCatching {
        vault.get("dsh:web:$environment")?.let(::dshWebOrigin)
    }.getOrNull().orEmpty()

    internal fun saveWebAddress(environment: String, address: String): Boolean {
        val origin = dshWebOrigin(address) ?: return false
        return runCatching { vault.put("dsh:web:$environment", origin) }
            .onFailure { mutable.update { it.copy(error = "没能保存地址，请重试。") } }.isSuccess
    }

    private fun outgoingKey(sessionId: String) = OutgoingKey(profile?.identity.orEmpty(), sessionId)

    private fun publishOutgoing(key: OutgoingKey) {
        val selected = mutable.value.selected ?: return
        if (outgoingKey(selected.id) == key)
            mutable.update { it.copy(outgoing = (outgoingBySession[key] ?: emptyList()).toList()) }
    }

    private fun client(): DshEngineClient = engine ?: error("请先连接 DeepSeek 引擎")
    internal fun engineClient(): EngineClient = client()
    /** Dev-machine host for the composer placeholder (Codex 式"在 <host> 上工作"). */
    internal val hostLabel: String get() = profile?.host.orEmpty()

    private fun action(block: suspend () -> Unit): Job = viewModelScope.launch {
        val epoch = generation
        mutable.update { it.copy(busy = true, error = null) }
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (epoch == generation) mutable.update { it.copy(error = e.message ?: "请求失败") } }
        finally { if (epoch == generation) mutable.update { it.copy(busy = false) } }
    }

    // ---- lifecycle -----------------------------------------------------

    fun enter() { active = true; foreground() }
    fun leave() { active = false; listJob?.cancel(); listJob = null }
    fun keepConnection() { visible = true; backgroundJob?.cancel(); backgroundJob = null }
    internal fun environmentChanging() { manuallyDisconnected = false; disconnect() }
    internal fun dismissChallenge() { mutable.update { it.copy(challenge = null) } }
    internal fun reloadEnvironment(): Boolean {
        val environment = runCatching { environmentStore.refresh() }.getOrElse { e ->
            disconnect(); mutable.update { it.copy(error = e.message ?: "无法读取连接配置") }; return false
        }
        val next = environment.profile.takeIf { _ -> environment.saved }
        if (environment.revision == appliedEnvironmentRevision && next == profile) return true
        val changed = next != profile
        appliedEnvironmentRevision = environment.revision
        profile = next
        if (changed) resetForEnvironment()
        return true
    }
    private fun resetForEnvironment() {
        cancelWork()
        disconnect()
        projections.clear(); outbox.reset(); outgoingBySession.clear()
        mutable.value = DshState()
    }
    private fun cancelWork() { job?.cancel(); job = null; listJob?.cancel(); listJob = null }
    fun foreground() {
        visible = true
        backgroundJob?.cancel(); backgroundJob = null
        if (!active) return
        if (!reloadEnvironment()) return
        if (!mutable.value.connected) { if (!manuallyDisconnected) connect(); return }
        refresh()
    }
    fun background() {
        if (!visible) return
        visible = false
        backgroundJob?.cancel()
        backgroundJob = viewModelScope.launch { delay(BACKGROUND_GRACE_MS); disconnect() }
    }
    fun disconnectManually() { manuallyDisconnected = true; disconnect() }

    private fun disconnect() {
        generation++
        cancelWork()
        connectionScope?.cancel(); connectionScope = null
        rpc?.close(); rpc = null; engine = null
        val old = transport; transport = null
        if (old != null && retiringTransport == null) retiringTransport = old
        viewModelScope.launch(Dispatchers.IO) { old?.close() }
        // In-flight prompts lose their channel: outcome unknown, never a failure, never replayed.
        // The vault record survives so the restore path can resurface the 待确认 bubble.
        for (sessionId in outbox.sessions()) {
            val key = outgoingKey(sessionId)
            outbox.takeInFlight(sessionId)?.let { inFlight -> outgoingLedger.uncertain(key, inFlight.commandId) }
            for (undelivered in outbox.drainUndispatched(sessionId))
                outgoingLedger.update(key, undelivered.commandId) {
                    it.copy(state = OutgoingState.FAILED, receipt = "连接断开，未发送") }
        }
        outbox.reset()
        sessionConfigs.clear(); pendingPermissions.clear(); permissionWrites.clear()
        mutable.update {
            it.copy(challenge = null, connected = false, busy = false, sending = false,
                sessionsFresh = false, permission = null, permissions = emptyList(), config = emptyList(), configBusy = false,
                sessions = it.visibleSessions, links = emptyMap(), runningCommands = emptyMap(), stoppingCommands = emptySet(),
                queue = emptyList(), queuedSessions = emptySet(), recoveryPhase = RecoveryPhase.Cached)
        }
    }

    fun connect() {
        if (!reloadEnvironment()) return
        manuallyDisconnected = false
        if (job?.isActive == true) return
        if (mutable.value.connected) { refresh(); return }
        job = viewModelScope.launch {
            val attempt = ++generation
            mutable.update { it.copy(busy = true, error = null) }
            try {
                val raw = vault.get("profile") ?: error("请先在连接页扫码配对开发机")
                val next = ConnectionProfile.from(JSONObject(raw))
                require(next.useDeviceKey) { "DeepSeek 引擎需要扫码配对的受限设备连接" }
                if (profile?.resumeIdentity != next.resumeIdentity) resetForEnvironment()
                profile = next
                val epoch = attempt
                val ssh = SshTransport(); transport = ssh
                try {
                    retiringTransport?.let { check(it.awaitClosed()) { "旧连接尚未释放，请稍后重连" }; retiringTransport = null }
                    val connectionDeadline = System.nanoTime() + 45_000_000_000L
                    withContext(RecoveryDeadline(connectionDeadline)) {
                        ssh.connect(next, vault, "", "", endpoint = com.gmch.codexremote.engines.BuiltinEndpoints.Dsh)
                    }
                    currentCoroutineContext().ensureActive()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                    val connection = RpcClient(ssh.input, ssh.output, { message ->
                        withContext(Dispatchers.Main.immediate) { if (epoch == generation) onAcpEvent(message) }
                    }, { error ->
                        viewModelScope.launch {
                            if (generation == epoch) {
                                disconnect()
                                mutable.update { s -> s.copy(error = "DeepSeek 连接中断，刷新重连。任务保留在开发机。") }
                            }
                        }
                    })
                    rpc = connection; connectionScope = scope
                    // R14: the outcome callback is only valid for the connection it was
                    // created on; a stale adapter's late settlement must not touch new state.
                    val adapter = DshEngineClient(EngineOrigin(next.resumeIdentity, "dsh", "acp-v1"), connection, scope) {
                            sessionRef, commandId, result -> if (epoch == generation) onTurnOutcome(sessionRef, commandId, result)
                        }
                    engine = adapter
                    val hello = withContext(RecoveryDeadline(connectionDeadline)) { adapter.handshake() }
                    mutable.update { it.copy(connected = true, agentVersion = hello.agentVersion, imagePrompt = hello.imagePrompt) }
                    loadSessions()
                    mutable.value.selected?.let(::reattach)
                } finally {
                    if (!mutable.value.connected || epoch != generation) {
                        ssh.close()
                        if (epoch == generation && retiringTransport == null) retiringTransport = ssh
                    }
                }
            } catch (e: HostIdentityException) {
                if (attempt == generation) mutable.update { it.copy(connected = false, challenge = e.challenge, error = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (attempt == generation) mutable.update { it.copy(connected = false, error = connectionFailureMessage(e, "跳板机")) }
            } finally { if (attempt == generation) mutable.update { it.copy(busy = false) } }
        }
    }

    fun refresh() {
        if (!mutable.value.connected) { connect(); return }
        loadSessions()
        mutable.value.selected?.let(::reattach)
    }

    suspend fun refreshSessions(): Boolean {
        if (!mutable.value.connected) return false
        val epoch = generation
        val before = listRevision
        dismissError()
        loadSessions()
        val read = listJob ?: return false
        read.join()
        return !read.isCancelled && epoch == generation && listRevision != before
    }

    private fun loadSessions() {
        if (!mutable.value.connected || listJob?.isActive == true) return
        val epoch = generation
        listJob = viewModelScope.launch {
            try {
                val page = client().sessions()
                if (epoch != generation) return@launch
                listRevision++
                mutable.update {
                    it.copy(sessions = page.items.map { row -> DshSessionRow(row.ref.nativeId, row.cwd) },
                        sessionCursor = page.next?.token, sessionsFresh = true, recoveryPhase = RecoveryPhase.Ready)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (epoch == generation) mutable.update { it.copy(error = e.message ?: "会话列表读取失败") } }
        }
    }

    fun moreSessions() {
        val cursor = mutable.value.sessionCursor ?: return
        val epoch = generation
        viewModelScope.launch {
            try {
                val adapter = client()
                val page = adapter.sessions(SessionQuery(SessionCursor(adapter.origin, cursor)))
                if (epoch != generation || mutable.value.sessionCursor != cursor) return@launch
                mutable.update { state ->
                    state.copy(sessions = (state.sessions + page.items.map { DshSessionRow(it.ref.nativeId, it.cwd) })
                        .distinctBy { it.id }, sessionCursor = page.next?.token)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (epoch == generation) mutable.update { it.copy(error = e.message ?: "会话列表读取失败") } }
        }
    }

    // ---- session lifecycle ---------------------------------------------

    fun open(session: DshSessionRow) {
        val target = DshOpenSession(session.id, session.cwd)
        if (mutable.value.selected == target) return
        select(target, resumed = true)
        reattach(target)
    }

    fun retryAttach() { mutable.value.selected?.let { reattach(it) } }

    private fun setPhase(open: DshOpenSession, phase: DshSessionPhase) {
        mutable.update { it.copy(links = it.links + (open.id to DshSessionLink(open, phase))) }
    }

    private fun reattach(open: DshOpenSession) {
        if (!mutable.value.connected) return
        when (mutable.value.links[open.id]?.phase) {
            null, DshSessionPhase.Failed -> setPhase(open, DshSessionPhase.Restoring)
            else -> return // Reopening during close waits for that close to settle.
        }
        val epoch = generation
        viewModelScope.launch {
            try {
                val adapter = client()
                val environment = profile?.resumeIdentity
                if (environment != null && open.id !in projections) {
                    val history = try { windows.read(environment, open.id) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    if (epoch != generation) return@launch
                    if (history?.selected?.cwd == open.cwd) {
                        projectionFor(open.id)?.restore(history.items)
                        if (mutable.value.selected?.id == open.id)
                            mutable.update { it.copy(items = projections[open.id]?.snapshot().orEmpty()) }
                    }
                }
                val options = adapter.resume(EngineSessionRef(adapter.origin, open.id, open.cwd))
                if (epoch != generation) return@launch
                sessionConfigs[open.id] = options
                setPhase(open, DshSessionPhase.Ready)
                if (mutable.value.selected?.id == open.id) mutable.update { it.copy(config = options, error = null,
                    items = projections[open.id]?.snapshot() ?: emptyList(), historyHint = true) }
                else closeIfIdle(open)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (epoch != generation) return@launch
                val failure = DshSessionLink(open, DshSessionPhase.Failed, DshOpenProblem.from(e))
                mutable.update { it.copy(links = it.links + (open.id to failure)) }
            }
        }
    }

    private fun select(target: DshOpenSession, resumed: Boolean) {
        mutable.value.selected?.let { open ->
            vault.put(key("draft", open.id), mutable.value.draft)
            sessionConfigs[open.id] = mutable.value.config
        }
        val ledgerKey = outgoingKey(target.id)
        // A persisted unconfirmed send restores its 待确认 bubble — never over a live record.
        val pending = vault.get(key("pending", target.id))?.let { runCatching { JSONObject(it) }.getOrNull() }
        val pendingId = pending?.string("commandId").orEmpty()
        if (pendingId.isNotBlank() && outgoingBySession[ledgerKey]?.any { it.clientId == pendingId } != true)
            outgoingLedger.add(ledgerKey, OutgoingMessage(target.id, pendingId, pending!!.string("text"),
                OutgoingState.UNCERTAIN, createdAt = messageTimestamp(pending.opt("submittedAtMs"))))
        mutable.update { state ->
            val sameSession = state.selected?.id == target.id
            state.copy(
                selected = target, sending = false,
                historyHint = resumed,
                items = if (sameSession) state.items else projections[target.id]?.snapshot() ?: emptyList(),
                outgoing = (outgoingBySession[ledgerKey] ?: emptyList()).toList(),
                queue = queuedRows(target.id),
                draft = if (sameSession) state.draft else vault.get(key("draft", target.id)).orEmpty(),
                notice = "", config = if (sameSession) state.config else sessionConfigs[target.id].orEmpty())
        }
        publishPermissions()
    }

    fun back() {
        val open = mutable.value.selected ?: return
        vault.put(key("draft", open.id), mutable.value.draft)
        sessionConfigs[open.id] = mutable.value.config
        mutable.update { it.copy(selected = null, sending = false, items = emptyList(), outgoing = emptyList(), queue = emptyList(),
            draft = "", historyHint = false, notice = "", config = emptyList()) }
        publishPermissions()
        closeIfIdle(open)
    }

    private fun closeIfIdle(open: DshOpenSession) {
        val s = mutable.value
        if (!s.connected || s.links[open.id]?.phase != DshSessionPhase.Ready ||
            open.id in s.runningSessions || open.id in s.queuedSessions ||
            s.permissions.any { it.sessionId == open.id }) return
        val scope = connectionScope ?: return
        val adapter = engine ?: return
        val epoch = generation
        setPhase(open, DshSessionPhase.Closing)
        scope.launch {
            try {
                adapter.closeSession(EngineSessionRef(adapter.origin, open.id, open.cwd))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (epoch == generation) {
                    setPhase(open, DshSessionPhase.Failed)
                    mutable.update { it.copy(error = "还不确定会话是否已关闭，请重新连接后查看。") }
                }
                return@launch
            }
            if (epoch != generation) return@launch
            // Preserve the directory entry until the server can list the unloaded session.
            mutable.update { state -> state.copy(links = state.links - open.id,
                sessions = (listOf(DshSessionRow(open.id, open.cwd)) + state.sessions).distinctBy { it.id }) }
            if (mutable.value.selected?.id == open.id) reattach(open)
            listJob?.cancel()
            listJob = null
            loadSessions()
        }
    }

    fun create(path: String) = action {
        val trimmed = path.trim()
        require(trimmed.startsWith('/')) { "请输入开发机上的绝对路径" }
        val adapter = client()
        val epoch = generation
        val created = adapter.create(EngineCreateRequest(UUID.randomUUID().toString(), trimmed))
        if (epoch != generation) return@action
        sessionConfigs[created.session.ref.nativeId] = created.configOptions
        val open = DshOpenSession(created.session.ref.nativeId, trimmed)
        setPhase(open, DshSessionPhase.Ready)
        rememberRecentPath(trimmed)
        select(open, resumed = false)
        mutable.update { it.copy(config = created.configOptions, items = emptyList(), error = null) }
    }

    fun draft(value: String) {
        mutable.update { it.copy(draft = value) }
        mutable.value.selected?.let { open -> vault.put(key("draft", open.id), value) }
    }

    private fun rememberRecentPath(path: String) {
        val list = runCatching { JSONArray(vault.get(key("recent")) ?: "[]") }.getOrNull() ?: JSONArray()
        val updated = JSONArray().put(path)
        for (index in 0 until list.length()) {
            val entry = list.optString(index)
            if (entry.isNotBlank() && entry != path && updated.length() < 8) updated.put(entry)
        }
        vault.put(key("recent"), updated.toString())
    }

    fun recentPaths(): List<String> = runCatching { JSONArray(vault.get(key("recent")) ?: "[]").strings() }
        .getOrDefault(emptyList()).take(8)

    // ---- send path -----------------------------------------------------

    fun send() = action {
        check(mutable.value.connected) { "请先连接 DeepSeek 引擎" }
        val open = mutable.value.selected ?: error("请先选择会话")
        check(mutable.value.sessionReady) { "会话尚未恢复，草稿已保留" }
        val text = mutable.value.draft.trim()
        check(text.isNotBlank()) { "请输入消息" }
        if (outbox.inFlight(open.id) == null) requireNoPending(open.id)
        val epoch = generation
        val commandId = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val ledgerKey = outgoingKey(open.id)
        outgoingLedger.add(ledgerKey, OutgoingMessage(open.id, commandId, text, OutgoingState.SENDING, createdAt = createdAt, precedingItemIds = mutable.value.items.takeLast(32).map { it.id }))
        val dispatch = outbox.offer(open.id, DshQueuedItem(commandId, text, createdAt))
        if (dispatch == null) {
            outgoingLedger.update(ledgerKey, commandId) {
                it.copy(state = OutgoingState.QUEUED, receipt = "本地排队，等待当前任务完成") }
            publishQueueState(open.id)
            if (vault.get(key("draft", open.id))?.trim() == text) vault.put(key("draft", open.id), "")
            mutable.update { it.copy(draft = "") }
        } else {
            // offer may resume an older paused head. The new input remains queued;
            // dispatch exactly the item that owns the outbox's in-flight slot.
            if (dispatch.item.commandId != commandId) {
                outgoingLedger.update(ledgerKey, commandId) {
                    it.copy(state = OutgoingState.QUEUED, receipt = "本地排队，等待当前任务完成") }
                if (vault.get(key("draft", open.id))?.trim() == text) vault.put(key("draft", open.id), "")
                mutable.update { it.copy(draft = "") }
            }
            publishQueueState(open.id)
            mutable.update { it.copy(sending = true) }
            try {
                dispatchPrompt(open, dispatch.item.commandId, dispatch.item.text, clearSubmittedDraft = dispatch.item.commandId == commandId)
            } finally {
                if (epoch == generation && mutable.value.selected?.id == open.id)
                    mutable.update { it.copy(sending = false) }
            }
        }
    }

    /** Fast by design: returns after the request frame is written (two-phase adapter). */
    private suspend fun dispatchPrompt(open: DshOpenSession, commandId: String, text: String, clearSubmittedDraft: Boolean = false) {
        val ledgerKey = outgoingKey(open.id)
        val adapter = client()
        val ref = EngineSessionRef(adapter.origin, open.id, open.cwd)
        val epoch = generation
        // Anchor at dispatch, after the previous answer, even for a promoted or paused head.
        val anchors = projections[open.id]?.snapshot().orEmpty().takeLast(32).map { it.id }
        outgoingLedger.update(ledgerKey, commandId) {
            it.copy(state = OutgoingState.SENDING, receipt = "", precedingItemIds = anchors)
        }
        try {
            requireNoPending(open.id)
            adapter.send(EngineMessage(ref, commandId, text)) {
                check(epoch == generation && engine === adapter) { "连接已变化，未发送" }
                requireNoPending(open.id)
                // Persist strictly before the wire write (review R3): a crash after this
                // point restores a 待确认 bubble instead of silently losing the record.
                vault.put(key("pending", open.id), obj("commandId" to commandId, "text" to text,
                    "submittedAtMs" to System.currentTimeMillis()).toString())
                // R13: clear the output marker HERE, before the frame can leave. Updates
                // for this turn cannot precede the server receiving the frame, so this
                // happens-before every chunk of the turn; resetting after send() returned
                // would race chunks that arrive between write and reset.
                projections[open.id]?.resetOutputMarker()
            }
            if (epoch != generation || !clearSubmittedDraft) return
            // Queued/automatic dispatch never owns a newer editor draft.
            // Bubble stays 发送中 while the turn runs; the outcome settles asynchronously.
            if (vault.get(key("draft", open.id))?.trim() == text) vault.put(key("draft", open.id), "")
            if (epoch == generation && mutable.value.selected?.id == open.id && mutable.value.draft.trim() == text)
                mutable.update { it.copy(draft = "") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Pre-write failures are definite non-delivery; anything already dispatched
            // settles through onTurnOutcome. Both paths may report the same commandId —
            // DshOutbox.settle is idempotent per commandId BY DESIGN (R19), so the
            // second report is always a no-op rather than a lucky coincidence.
            if (epoch == generation) onTurnOutcome(ref, commandId,
                if (e is RpcException) DshTurnResult.Rejected(e.code, e.message.orEmpty())
                else DshTurnResult.WriteIncomplete(e.message ?: e.javaClass.simpleName))
            throw e
        }
    }

    /** Terminal callback from the adapter; one settlement per commandId. */
    private fun onTurnOutcome(session: EngineSessionRef, commandId: String, result: DshTurnResult) {
        val epoch = generation
        val sessionId = session.nativeId
        val ledgerKey = outgoingKey(sessionId)
        val sawOutput = projections[sessionId]?.sawOutput ?: false
        // The queue only auto-continues while the connection is live and the session is open.
        val canContinue = mutable.value.sessionReady && mutable.value.selected?.id == sessionId
        val effect = outbox.settle(sessionId, commandId, result, sawOutput, canContinue) ?: return
        if (epoch != generation) return
        val bubble = when (effect.settlement.state) {
            DshTurnState.COMPLETED, DshTurnState.NO_OUTPUT, DshTurnState.INTERRUPTED, DshTurnState.LENGTH_LIMITED -> OutgoingState.ACCEPTED
            DshTurnState.FAILED -> OutgoingState.FAILED
            DshTurnState.UNCERTAIN -> OutgoingState.UNCERTAIN
        }
        outgoingLedger.update(ledgerKey, commandId) { it.copy(state = bubble, receipt = effect.settlement.receipt) }
        if (effect.settlement.state != DshTurnState.UNCERTAIN) clearOwnedPending(sessionId, commandId)
        mutable.update { it.copy(stoppingCommands = it.stoppingCommands - commandId) }
        publishQueueState(sessionId)
        if (bubble == OutgoingState.ACCEPTED) saveSettledWindow(session)
        val next = effect.nextDispatch
        if (next != null && epoch == generation && mutable.value.selected?.id == sessionId && mutable.value.connected)
            dispatchNext(DshOpenSession(sessionId, session.workspacePath), next.item)
    }

    /** ACP does not replay old updates. Save only display data from completed work.
     * Local queued / failed / unconfirmed messages never become synthetic history. */
    private fun saveSettledWindow(session: EngineSessionRef) {
        val environment = profile?.resumeIdentity ?: return
        val id = session.nativeId
        val items = projections[id]?.snapshot().orEmpty()
        val accepted = outgoingBySession[outgoingKey(id)].orEmpty().filter { it.state == OutgoingState.ACCEPTED }
        val summary = SessionInfo(id, dshTitle(session.workspacePath, id), session.workspacePath, "", "notLoaded", 0)
        val observed = System.currentTimeMillis()
        viewModelScope.launch {
            try {
                val window = withContext(Dispatchers.Default) {
                    buildChatRows(items, accepted).mapNotNull { row ->
                        row.item ?: row.outgoing?.let {
                            TimelineItem("local:${it.clientId}", "userMessage", it.text,
                                clientId = it.clientId, timestampMs = it.createdAt)
                        }
                    }
                }
                windows.save(ResumeSnapshot(environment, selected = summary, items = window), observed)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (profile?.resumeIdentity == environment && mutable.value.selected?.id == id)
                    mutable.update { it.copy(notice = "本机历史保存失败，当前回复仍可查看") }
            }
        }
    }

    private fun dispatchNext(open: DshOpenSession, item: DshQueuedItem) {
        viewModelScope.launch {
            try { dispatchPrompt(open, item.commandId, item.text) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* settled through the outcome path or dispatchPrompt itself */ }
        }
    }

    /** Queue rows are purely local: removal and reorder need no server surface (D11). */
    fun editQueued(item: QueuedMessage, text: String) {
        val state = mutable.value
        val id = state.selected?.id ?: return
        if (!state.sessionReady || item !in state.queue || !outbox.editQueued(id, item.id, item.text, text)) return
        outgoingLedger.update(outgoingKey(id), item.clientId) { it.copy(text = text) }
        publishQueueState(id)
    }

    fun removeQueued(item: QueuedMessage) {
        val selected = mutable.value.selected ?: return
        val removed = outbox.removeQueued(selected.id, item.id) ?: return
        outgoingLedger.remove(outgoingKey(selected.id), removed.commandId)
        publishQueueState(selected.id)
    }

    fun promoteQueued(item: QueuedMessage) {
        val selected = mutable.value.selected ?: return
        if (!mutable.value.sessionReady || !outbox.promoteQueued(selected.id, item.id)) return
        publishQueueState(selected.id)
        continueQueueIfIdle(selected)
    }

    /** A paused queue resumes explicitly: 立即发送 on the head dispatches it (D16). */
    private fun continueQueueIfIdle(open: DshOpenSession) {
        if (!mutable.value.sessionReady || outbox.inFlight(open.id) != null) return
        try { requireNoPending(open.id) }
        catch (e: Exception) { mutable.update { it.copy(error = e.message) }; return }
        val head = outbox.dispatchHead(open.id) ?: return
        publishQueueState(open.id)
        dispatchNext(open, head)
    }

    /** The no-replay hint is initial orientation, not a permanent state (D12). */
    fun dismissHistoryHint() { mutable.update { it.copy(historyHint = false) } }

    fun stop(expected: String? = mutable.value.selected?.let { mutable.value.runningCommands[it.id] }) = action {
        val open = mutable.value.selected ?: return@action
        val current = outbox.inFlight(open.id) ?: return@action
        if (current.commandId != expected || expected in mutable.value.stoppingCommands) return@action
        val adapter = client()
        mutable.update { it.copy(stoppingCommands = it.stoppingCommands + current.commandId) }
        try {
            adapter.interrupt(EngineSessionRef(adapter.origin, open.id, open.cwd), "", current.commandId)
        } catch (e: Exception) {
            mutable.update { it.copy(stoppingCommands = it.stoppingCommands - current.commandId) }
            throw e
        }
    }

    private fun requireNoPending(sessionId: String) {
        check(vault.get(key("pending", sessionId)) == null) { "还不确定上一条有没有发出，请先查看聊天记录。" }
    }

    private fun clearOwnedPending(sessionId: String, commandId: String) {
        val name = key("pending", sessionId)
        val raw = vault.get(name) ?: return
        if (JSONObject(raw).string("commandId") == commandId) vault.put(name, null)
    }

    /** Manual reconciliation only: dsh has no command/query surface (review D6). */
    fun acknowledgeUncertain(message: OutgoingMessage) {
        val selected = mutable.value.selected ?: return
        if (message.sessionId != selected.id) return
        val current = outgoingBySession[outgoingKey(selected.id)]?.find { it.clientId == message.clientId } ?: return
        if (current.state != OutgoingState.UNCERTAIN) return
        clearOwnedPending(selected.id, message.clientId)
        outgoingLedger.remove(outgoingKey(selected.id), message.clientId)
    }

    /** Banner action: drop every 待确认 record of the open session after manual checking. */
    fun acknowledgeAllUncertain() {
        val selected = mutable.value.selected ?: return
        val ledgerKey = outgoingKey(selected.id)
        val uncertain = outgoingBySession[ledgerKey].orEmpty().filter { it.state == OutgoingState.UNCERTAIN }
        if (uncertain.isEmpty()) return
        uncertain.forEach { clearOwnedPending(selected.id, it.clientId) }
        uncertain.forEach { outgoingLedger.remove(ledgerKey, it.clientId) }
    }

    fun dismissFailed(message: OutgoingMessage) {
        val selected = mutable.value.selected ?: return
        if (message.sessionId != selected.id) return
        val current = outgoingBySession[outgoingKey(selected.id)]?.find { it.clientId == message.clientId } ?: return
        if (current.state == OutgoingState.FAILED) outgoingLedger.remove(outgoingKey(selected.id), message.clientId)
    }

    // ---- live events ---------------------------------------------------

    /** Router for every server-initiated message on the ACP channel. */
    private suspend fun onAcpEvent(message: JSONObject) {
        when {
            message.has("method") && message.has("id") -> onServerRequest(message)
            message.string("method") == "session/update" -> {
                val params = message.optJSONObject("params") ?: return
                val sessionId = params.string("sessionId")
                val update = params.optJSONObject("update") ?: return
                if (update.string("sessionUpdate") == "config_option_update") {
                    if (mutable.value.links[sessionId]?.phase != DshSessionPhase.Ready) return
                    val options = DshConfigOptions.snapshot(update) ?: return
                    sessionConfigs[sessionId] = options
                    if (mutable.value.selected?.id == sessionId) mutable.update { it.copy(config = options) }
                    return
                }
                val projection = projectionFor(sessionId) ?: return
                projection.apply(update)
                if (mutable.value.selected?.id == sessionId)
                    mutable.update { it.copy(items = projection.snapshot()) }
            }
        }
    }

    /** Only sessions this connection knows about get a buffer; the map stays bounded. */
    private fun projectionFor(sessionId: String): com.gmch.codexremote.engines.dsh.AcpProjection? {
        projections[sessionId]?.let { return it }
        if (sessionId in mutable.value.links || sessionId == mutable.value.selected?.id) {
            val projection = com.gmch.codexremote.engines.dsh.AcpProjection()
            if (projections.size >= 8) projections.keys.firstOrNull { it != mutable.value.selected?.id }
                ?.let { projections.remove(it) }
            projections[sessionId] = projection
            return projection
        }
        return null
    }

    private fun publishPermissions() {
        val requests = pendingPermissions.values.toList()
        mutable.update { state -> state.copy(permissions = requests,
            permission = requests.firstOrNull { it.sessionId == state.selected?.id } ?: requests.firstOrNull()) }
    }

    private suspend fun onServerRequest(message: JSONObject) {
        val request = DshPermissionRequest.parse(message)
        if (request != null) {
            pendingPermissions.putIfAbsent(PendingApproval.keyOf(request.rawId), request)
            publishPermissions()
            return
        }
        runCatching { rpc?.write(obj("id" to message.opt("id"), "error" to obj("code" to -32601,
            "message" to "pockethelm dsh client does not implement this method"))) }
    }

    fun answerPermission(optionId: String, expected: DshPermissionRequest? = mutable.value.permission) {
        val request = expected ?: return
        if (optionId !in setOf("allow-once", "reject-once") || request.options.none { it.optionId == optionId }) return
        respondPermission(request, permissionSelected(optionId))
    }

    fun dismissPermission(expected: DshPermissionRequest? = mutable.value.permission) {
        expected?.let { respondPermission(it, permissionCancelled()) }
    }

    private fun respondPermission(request: DshPermissionRequest, answer: JSONObject) {
        val id = PendingApproval.keyOf(request.rawId)
        if (request.sessionId != mutable.value.selected?.id || pendingPermissions[id] !== request) return
        val connection = rpc ?: return
        val epoch = generation
        if (!permissionWrites.add(id)) return
        viewModelScope.launch {
            try {
                if (epoch != generation || rpc !== connection || pendingPermissions[id] !== request) return@launch
                connection.respond(request.rawId, answer)
                if (epoch == generation && pendingPermissions[id] === request) {
                    pendingPermissions.remove(id); publishPermissions()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (epoch == generation) mutable.update { it.copy(error = "应答发送失败：${e.message ?: "请重试"}") } }
            finally { if (epoch == generation) permissionWrites.remove(id) }
        }
    }

    // ---- config --------------------------------------------------------

    fun setConfig(configId: String, value: String) = action {
        val open = mutable.value.selected ?: return@action
        val epoch = generation
        check(mutable.value.sessionReady) { "请等待会话恢复后再修改设置" }
        val link = mutable.value.links[open.id]
        mutable.update { it.copy(configBusy = true) }
        try {
            val adapter = client()
            val options = adapter.setConfigOption(EngineSessionRef(adapter.origin, open.id, open.cwd), configId, value)
            if (epoch != generation || mutable.value.links[open.id] !== link) return@action
            sessionConfigs[open.id] = options
            if (mutable.value.selected?.id == open.id) mutable.update { it.copy(config = options, notice = "已切换，下次调用模型时使用新设置。") }
        } finally {
            if (epoch == generation) mutable.update { it.copy(configBusy = false) }
        }
    }

    fun dismissError() { mutable.update { it.copy(error = null) } }
    fun dismissNotice() { mutable.update { it.copy(notice = "") } }

    private fun queuedRows(sessionId: String): List<QueuedMessage> =
        outbox.queued(sessionId).map { QueuedMessage(it.commandId, it.commandId, it.text) }

    /** Derive the directory and the open conversation from the same outbox change. */
    private fun publishQueueState(sessionId: String) {
        val rows = queuedRows(sessionId)
        val running = outbox.inFlight(sessionId)?.commandId
        mutable.update { state ->
            state.copy(
                queue = if (state.selected?.id == sessionId) rows else state.queue,
                runningCommands = if (running == null) state.runningCommands - sessionId
                    else state.runningCommands + (sessionId to running),
                queuedSessions = if (rows.isNotEmpty()) state.queuedSessions + sessionId else state.queuedSessions - sessionId)
        }
    }

    override fun onCleared() { disconnect(); super.onCleared() }
}
