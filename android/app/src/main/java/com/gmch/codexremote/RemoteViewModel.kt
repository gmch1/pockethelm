package com.gmch.codexremote

import android.app.Application
import com.gmch.codexremote.application.OutgoingLedger
import com.gmch.codexremote.application.CodexConversation
import com.gmch.codexremote.application.CodexWorkspace
import com.gmch.codexremote.application.CodexSubmission
import com.gmch.codexremote.application.CodexDispatch
import com.gmch.codexremote.application.CodexThreadSync
import com.gmch.codexremote.data.CodexEditorStore
import com.gmch.codexremote.data.UploadJournal
import com.gmch.codexremote.data.ConversationCache
import android.net.Uri
import com.gmch.codexremote.app.EnvironmentStore
import com.gmch.codexremote.app.EnvironmentController
import com.gmch.codexremote.engines.verifyLegacyEnvironment
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.codex.CodexAttachment
import com.gmch.codexremote.engines.codex.AccessMode
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.engines.contract.SessionQuery
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class UiState(
    val profile: ConnectionProfile = ConnectionProfile(), val saved: Boolean = false,
    val useHost: Boolean = false,
    val blockedQueues: Set<String> = emptySet(),
    val documentUpload: Boolean = false,
    val historyStage: String = "读取会话信息",
    val recoveryPhase: RecoveryPhase = RecoveryPhase.Cached,
    val connected: Boolean = false, val busy: Boolean = false, val foreground: Boolean = false,
    val sessionsCached: Boolean = false, val historyCached: Boolean = false,
    val status: String = "尚未连接", val error: String? = null, val challenge: HostChallenge? = null,
    val tab: Int = 0, val sessions: List<SessionInfo> = emptyList(), val cursor: String? = null,
    val selected: SessionInfo? = null, val items: List<TimelineItem> = emptyList(), val historyCursor: String? = null,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val handoffs: List<QueuedMessage> = emptyList(),
    val queue: List<QueuedMessage> = emptyList(), val projects: List<String> = emptyList(),
    val preferQueue: Boolean = true, val projectsError: String? = null, val pins: Set<String> = emptySet(),
    val archives: List<SessionInfo> = emptyList(), val archiveCursor: String? = null, val archiveError: String? = null,
    val draft: String = "", val uncertain: JSONObject? = null, val diff: String = "", val lastSync: Long = 0,
    val targetKeyName: String = "未导入", val jumpKeyName: String = "未导入", val version: String = "",
    val models: List<ModelOption> = emptyList(), val modelsLoading: Boolean = false, val modelsError: String? = null,
    val olderLoading: Boolean = false, val olderFailed: Boolean = false,
    val historyLoading: Boolean = false, val historyError: String? = null, val sending: Boolean = false,
    val modelSettings: ModelSettings? = null, val settingsNotice: String? = null,
    val contextUsage: Map<String, ContextUsage> = emptyMap(),
    val quota: AccountQuota? = null, val quotaLoading: Boolean = false, val quotaError: String? = null,
    val approvals: List<PendingApproval> = emptyList(), val prompts: List<CodexPrompt> = emptyList(),
    val draftRevision: String = "", val editorLoading: Boolean = false,
    val editorError: String? = null, val recoveredQueue: JSONObject? = null,
    val queueError: String? = null, val stopping: Boolean = false, val replacing: Boolean = false,
    val pendingSessions: Set<String> = emptySet(),
    val previousDiffs: Map<String, String> = emptyMap(),
    val attachments: List<ChatAttachment> = emptyList(), val attachmentsBusy: Boolean = false,
    val uploadStatus: String? = null, val failedPhoto: String? = null
)

class RemoteViewModel(app: Application) : AndroidViewModel(app) {
    private val environmentStore = EnvironmentStore.forApp(app)
    private val vault = environmentStore.vault
    private var appliedEnvironmentRevision = -1L
    internal val environmentRevision get() = appliedEnvironmentRevision
    internal val connectionRevision get() = epoch.toLong()
    private val mutable = MutableStateFlow(UiState())
    val state = mutable.asStateFlow()
    private val actions = Mutex()
    private val actionJobs = mutableSetOf<Job>()
    private var transport: SshTransport? = null
    private var retiringTransport: SshTransport? = null
    private var rpc: RpcClient? = null
    private var connectionJob: Job? = null
    private var refreshJob: Job? = null
    private var modelsJob: Job? = null
    private var quotaJob: Job? = null
    private var quotaDeferred = false
    private var quotaRefreshPending = false
    private var accountVersion = 0
    private var modelsRequest = 0
    private var quotaRequest = 0
    private val settingsRevisions = mutableMapOf<String, Long>()
    private var epoch = 0
    private var selectionVersion = 0
    private val workspace = CodexWorkspace()
    private val timeline get() = workspace.thread(checkNotNull(mutable.value.selected).id).items
    private val editors = CodexEditorStore(vault, java.io.File(app.noBackupFilesDir, "draft-photos"))
    private val windows = ConversationCache(app, vault)
    private var editorRead: Job? = null
    private val submitting = mutableMapOf<OutgoingKey, String>()
    private val removingQueued = mutableSetOf<Pair<String, String>>()
    private val answering = mutableSetOf<Pair<Int, String>>()
    private fun address(id: String) = CodexEditorStore.Address(localKey("draft", id), localKey("pending", id))
    private var photoCache = PhotoCache()
    private val imageProcessor by lazy { ImageProcessor(app) }
    private val attachmentSerial = java.util.concurrent.atomic.AtomicLong(0)
    // attachmentId -> dev-machine path written this scope. A retried batch reuses its path.
    private val journals = mutableMapOf<String, UploadJournal>()
    private fun journal() = journals.getOrPut(mutable.value.profile.identity) {
        UploadJournal(vault, mutable.value.profile.identity)
    }
    private val writtenFiles = LinkedHashMap<String, String>()
    // Ids whose message may already reference the file (dispatch started, outcome known or
    // unknown): never fs/remove'd. Once a send settles, entries leave writtenFiles instead.
    private val protectedIds = HashSet<String>()
    // Attachment IDs belonging to an active send() before dispatch reaches beforeDispatch:
    // protects newly uploaded remote temp files from concurrent back()/discardAttachmentDraft().
    private val inFlightAttachments = HashSet<String>()
    private var media: MediaLink? = null
    internal val supportsPreviews get() = media != null
    private val previews = com.gmch.codexremote.data.PreviewCache(java.io.File(app.cacheDir, "media-v1"), vault)
    private var queueSummary = false
    private var summaryJob: Job? = null
    private var hostChunkedFiles = false
    private var hostCompactHistory = false
    // Only the debounce timer belongs to the screen. A queued disk write must survive
    // ViewModel.clear(), which cancels viewModelScope before calling onCleared().
    private class DraftWrite(val text: String, val revision: String) {
        var write: Deferred<Result<Unit>>? = null
    }
    private val dirtyDrafts = mutableMapOf<CodexEditorStore.Address, DraftWrite>()
    private var draftTimer: Job? = null
    private val draftWriter = CoroutineScope(Dispatchers.Main.immediate)
    private var lastLiveEventAt = 0L
    private var lastLiveEventThreadId = ""
    private val prefsDisk = Dispatchers.IO.limitedParallelism(1)
    // Locally-sent messages awaiting reconciliation, keyed by environment identity + session
    // so a profile switch or a conversation switch never leaks records across.
    private val outgoingLedger = OutgoingLedger(::publishOutgoing)
    private val outgoingBySession = outgoingLedger.records
    private val cache = ResumeCache(app, "codex")
    private val restoreJob: Job
    private var backgroundJob: Job? = null
    private var statusJob: Job? = null
    private var listVersion = 0
    private var loadedPages = 1
    internal val recovery = SessionRecovery(viewModelScope)
    private val sync = CodexThreadSync(viewModelScope, mutable, workspace, recovery, outgoingLedger,
        { rpc }, ::sessionClient, { epoch }, { selectionVersion }, ::acceptSettings, ::reconcilePending)
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var connectedAt = 0L
    private var manuallyDisconnected = false
    private val pausedAux = mutableSetOf<String>()
    private var backgroundAt = 0L
    private var listSyncedAt = 0L
    private var projectsSyncedAt = 0L

    init {
        runCatching {
            val environment = environmentStore.refresh()
            appliedEnvironmentRevision = environment.revision
            mutable.update { it.copy(profile = environment.profile, saved = environment.saved, useHost = hostEnabled(environment.profile), pins = readPins(environment.profile), preferQueue = vault.get("follow-up") != "steer",
                tab = if (environment.saved) 0 else 2,
                targetKeyName = environment.targetKeyName, jumpKeyName = environment.jumpKeyName) }
        }.onFailure { fail(it) }
        val identity = mutable.value.profile.resumeIdentity
        restoreJob = viewModelScope.launch {
            if (!mutable.value.saved) return@launch
            val restored = cache.read(identity) ?: return@launch
            if (mutable.value.profile.resumeIdentity != identity || selectionVersion != 0) return@launch
            mutable.update { it.copy(sessions = restored.sessions, projects = restored.projects,
                tab = restored.tab, sessionsCached = true, status = "上次记录 · 等待连接") }
            restored.selected?.let { session ->
                openThread(session)
                val cached = workspace.thread(session.id).restoreWindow(restored.items)
                mutable.update { it.copy(items = timeline.values.toList(), tab = restored.tab,
                    historyCached = cached, historyError = null) }
                editorRead?.join()
            }
        }
        viewModelScope.launch {
            restoreJob.join()
            state.map { if (it.saved) ResumeSnapshot.codex(it) else null }.distinctUntilChanged().conflate().collect { snapshot ->
                if (snapshot != null) try {
                    cache.write(snapshot)
                    windows.save(snapshot)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                // Bound flash write amplification heavily during active streaming while
                // keeping fast checkpoints on idle/turn-completion transitions.
                delay(if (mutable.value.selected?.runtime == "active") 4_000L else 500L)
            }
        }
    }

    private fun fail(t: Throwable) { mutable.update { it.copy(error = t.message ?: t.javaClass.simpleName) } }
    fun dismissError() { mutable.update { it.copy(error = null) } }
    fun tab(index: Int) { mutable.update { it.copy(tab = index) } }
    private fun localKey(type: String, id: String) = "$type:${mutable.value.profile.identity}:$id"
    private fun client() = rpc ?: error("请先连接开发机")
    internal fun sessionClient(connection: RpcClient = client()) = CodexEngineClient(
        EngineOrigin(mutable.value.profile.resumeIdentity, "codex", mutable.value.profile.binary),
        connection, mutable.value.profile.root, chunkedFileRead = hostChunkedFiles,
        compactHistory = hostCompactHistory, media = media)
    private fun action(block: suspend () -> Unit): Job {
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
        val generation = epoch
        actions.withLock {
            if (generation != epoch) return@withLock
            mutable.update { it.copy(busy = true, error = null) }
            try { block() } catch (e: CancellationException) { throw e }
            catch (t: Throwable) { if (generation == epoch) fail(t) }
            finally { if (generation == epoch) mutable.update { it.copy(busy = false) } }
        }
            } finally { actionJobs.remove(job) }
        }
        actionJobs.add(job); job.start()
        return job
    }
    private fun cancelEnvironmentActions() { actionJobs.toList().forEach { it.cancel() } }

    fun foreground() {
        val alreadyVisible = mutable.value.foreground
        backgroundJob?.cancel(); backgroundJob = null
        mutable.update { it.copy(foreground = true) }
        if (!reloadEnvironment()) return
        if (!mutable.value.saved) return
        if (!mutable.value.connected) { if (!manuallyDisconnected) connect(); return }
        if (alreadyVisible) return
        scheduleRefresh()
        refreshBlocked()
        val interruptedAux = pausedAux.toSet(); pausedAux.clear()
        if ("aux:refreshModels" in interruptedAux) refreshModels()
        if ("aux:refreshQuota" in interruptedAux) refreshQuota()
        if ("aux:session-status" in interruptedAux) refreshSessionStatuses()
        // The age shortcut is valid only after a completed read. A canceled first
        // read/refresh must restart even when the background visit lasted one frame.
        if (mutable.value.recoveryPhase == RecoveryPhase.Ready && !mutable.value.historyCached &&
            mutable.value.selected?.runtime != "active" && System.currentTimeMillis() - backgroundAt < 5_000) {
            mutable.value.selected?.let { checkLatestTurn(it); recoverReceipts(it.id) }
            return
        }
        recoverCurrent()
    }

    /** One current detail target; list refreshes cannot swallow a selected-session read. */
    private var detailDirty = false
    private fun recoverCurrent(requestFreshRead: Boolean = false): Job? {
        if (!mutable.value.connected) return null
        val session = mutable.value.selected
        if (requestFreshRead && session != null) detailDirty = true
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            session?.id ?: "list", selectionVersion)
        fun current() = epoch == target.generation && selectionVersion == target.selection &&
            mutable.value.profile.resumeIdentity == target.environment && mutable.value.selected?.id == session?.id
        return recovery.launch(if (session == null) "list" else "detail", target, ::current,
            started = { mutable.update { it.copy(recoveryPhase = RecoveryPhase.Restoring,
                historyLoading = session != null, historyStage = "读取会话信息", historyError = null, error = null) } },
            failed = { e -> mutable.update { it.copy(recoveryPhase = RecoveryPhase.Failed,
                historyLoading = false, historyError = if (session != null) e.message else it.historyError,
                error = e.message) } },
            finished = { mutable.update { it.copy(historyLoading = false,
                recoveryPhase = if (it.recoveryPhase == RecoveryPhase.Failed) it.recoveryPhase else RecoveryPhase.Ready) } }) {
            if (session != null) {
                editorRead?.join()
                // A write ACK may race an earlier refresh. Coalesce invalidations without
                // cancelling a frame that has already started writing on the shared RPC.
                while (current()) {
                    detailDirty = false
                    sync.loadThreadGuarded(session.id)
                    if (!detailDirty) break
                }
            }
            else {
                loadSessions(false)
                if (mutable.value.projects.isEmpty() || System.currentTimeMillis() - projectsSyncedAt > 60_000) refreshProjects()
            }
        }
    }

    private fun pauseRecovery(all: Boolean = false) {
        recovery.cancel("head")
        recovery.cancel("receipt")
        recovery.cancel("queue")
        recovery.cancel("older")
        if (all) {
            pausedAux += recovery.activeLanes().filter { it == "aux:refreshModels" || it == "aux:refreshQuota" || it == "aux:session-status" }
            recovery.cancelAll()
        } else { recovery.cancel("detail"); recovery.cancel("list") }
        // Keep a successfully loaded target fresh across short pauses; navigation
        // always invalidates it, and interrupted/failed reads remain eligible to retry.
        mutable.update { it.copy(historyLoading = false, olderLoading = false, olderFailed = false,
            recoveryPhase = if (all && it.recoveryPhase == RecoveryPhase.Ready) RecoveryPhase.Ready else RecoveryPhase.Cached) }
    }
    fun disconnectManually() { manuallyDisconnected = true; reconnectAttempt = 0; disconnect() }
    fun keepConnection() { backgroundJob?.cancel(); backgroundJob = null }
    fun leave() {
        photoCache.cancelPending()
        flushDraft()
        mutable.update { it.copy(foreground = false) }
        backgroundAt = System.currentTimeMillis()
        refreshJob?.cancel()
        pauseRecovery(all = true)
    }
    fun background() {
        flushDraft()
        pauseRecovery(all = true)
        mutable.update { it.copy(foreground = false) }
        backgroundAt = System.currentTimeMillis()
        refreshJob?.cancel()
        if (mutable.value.saved) {
            val snapshot = ResumeSnapshot.codex(mutable.value)
            viewModelScope.launch { runCatching { cache.write(snapshot) } }
        }
        backgroundJob?.cancel()
        backgroundJob = viewModelScope.launch {
            delay(BACKGROUND_GRACE_MS)
            disconnect("已断开，返回应用将自动重连")
        }
    }
    fun disconnect(reason: String = "已断开，电脑上的任务会继续运行") {
        reconnectJob?.cancel(); reconnectJob = null
        epoch++
        photoCache.cancelPending()
        media?.close(); media = null
        queueSummary = false; summaryJob?.cancel(); summaryJob = null
        hostChunkedFiles = false
        hostCompactHistory = false
        lastLiveEventAt = 0L
        lastLiveEventThreadId = ""
        inFlightAttachments.clear()
        workspace.disconnect()
        sync.reset()
        submitting.clear()
        answering.clear()
        attachmentSerial.incrementAndGet()
        backgroundJob?.cancel(); backgroundJob = null; statusJob?.cancel()
        connectionJob?.cancel(); connectionJob = null; refreshJob?.cancel()
        pauseRecovery(all = true)
        pausedAux.clear() // A new connection starts fresh global reads itself.
        modelsJob?.cancel(); quotaJob?.cancel(); quotaRefreshPending = false
        watch?.cancel(); watch = null
        rpc?.close(); rpc = null
        val old = transport; transport = null
        if (old != null && retiringTransport == null) retiringTransport = old
        viewModelScope.launch(Dispatchers.IO) { old?.close() }
        // A request still in flight loses its channel: the outcome is unknown, never a failure.
        outgoingBySession.keys.toList().forEach { markOutgoingUncertain(it) }
        mutable.update {
            it.copy(connected = false, replacing = false, historyCached = it.selected != null, blockedQueues = emptySet(), documentUpload = false, busy = false, sending = false, stopping = false, queue = emptyList(), handoffs = emptyList(),
                queueError = null, historyLoading = false, recoveryPhase = RecoveryPhase.Cached,
                selected = it.selected?.copy(runtime = "notLoaded", activeTurnId = "", lastTurnStatus = ""),
                // A session opened but never loaded must not fall back to the new-thread empty state.
                historyError = if (it.selected != null && it.items.isEmpty() && it.historyLoading)
                    "连接已断开，未能加载会话内容，重连后重试" else it.historyError,
                status = reason, challenge = null,
                modelsLoading = false, quotaLoading = false, modelSettings = it.modelSettings?.copy(confirmed = false),
                // Local cards die with the connection; the server keeps the request for
                // other clients and a stale answer must never reach a new connection.
                approvals = emptyList(), prompts = emptyList(),
                attachmentsBusy = false, uploadStatus = null)
        }
        writtenFiles.clear()
    }

    internal fun environmentChanging() { flushDraft(); cancelEnvironmentActions(); manuallyDisconnected = false; disconnect() }
    internal fun reloadEnvironment(): Boolean {
        return runCatching {
            val next = environmentStore.refresh()
            if (next.revision == appliedEnvironmentRevision) return true
            val profileChanged = next.profile != mutable.value.profile
            cancelEnvironmentActions()
            disconnect()
            appliedEnvironmentRevision = next.revision
            if (profileChanged) {
                flushDraft()
                photoCache = PhotoCache()
                protectedIds.clear()
                settingsRevisions.clear()
                loadedPages = 1
                projectsSyncedAt = 0
                selectionVersion++; editorRead?.cancel(); workspace.clear(); outgoingBySession.clear()
                mutable.update { it.copy(sessions = emptyList(), selected = null, items = emptyList(), queue = emptyList(), handoffs = emptyList(),
                    attachments = emptyList(), uploadStatus = null, failedPhoto = null, contextUsage = emptyMap(),
                    projects = emptyList(), projectsError = null, pins = readPins(next.profile), archives = emptyList(), archiveCursor = null, archiveError = null, cursor = null, draft = "", uncertain = null, editorError = null, recoveredQueue = null, diff = "",
                    previousDiffs = emptyMap(), outgoing = emptyList(), pendingSessions = emptySet(), editorLoading = false, draftRevision = "",
                    sessionsCached = false, historyCached = false, models = emptyList(), modelsError = null,
                    modelSettings = null, settingsNotice = null, quota = null, quotaError = null) }
            }
            mutable.update { it.copy(profile = next.profile, saved = next.saved, useHost = hostEnabled(next.profile),
                targetKeyName = next.targetKeyName, jumpKeyName = next.jumpKeyName) }
        }.onFailure { disconnect(); fail(it) }.isSuccess
    }

    // Transitional API for existing integration harnesses. Configuration logic lives
    // exclusively in the app service; production UI uses AppViewModel directly.
    private val legacyEnvironment by lazy {
        EnvironmentController(getApplication(), viewModelScope, environmentStore, ::verifyLegacyEnvironment,
            beforeChange = ::environmentChanging,
            changed = { reconnect -> reloadEnvironment(); if (reconnect && mutable.value.saved && mutable.value.foreground) connect() }
        ).also { controller ->
            viewModelScope.launch {
                controller.state.collect { env ->
                    mutable.update { it.copy(busy = env.busy || connectionJob?.isActive == true,
                        error = env.error ?: if (env.busy) null else it.error,
                        status = if (env.busy || env.error != null) env.status else it.status,
                        tab = if (env.pairingCompleted > 0) 0 else it.tab) }
                }
            }
        }
    }
    @Deprecated("Use the application environment service")
    fun saveProfile(profile: ConnectionProfile, targetPass: String, jumpPass: String) = legacyEnvironment.saveProfile(profile, targetPass, jumpPass)
    @Deprecated("Use the application environment service")
    fun importKey(uri: Uri, jump: Boolean) = legacyEnvironment.importKey(uri, jump)
    @Deprecated("Use the application environment service")
    fun pair(raw: String) = legacyEnvironment.pair(raw)
    @Deprecated("Use the application environment service")
    fun pairImage(uri: Uri) = legacyEnvironment.pairImage(uri)
    @Deprecated("Use the application environment service")
    fun trustHost() { mutable.value.challenge?.takeUnless { it.changed }?.let(legacyEnvironment::trust) }
    fun cancelTrust() { mutable.update { it.copy(challenge = null, status = "尚未信任主机") } }

    private fun scheduleReconnect() {
        val s = mutable.value
        if (!s.saved || s.connected || s.challenge != null || reconnectJob?.isActive == true) return
        val wait = reconnectDelay(reconnectAttempt, s.foreground, manuallyDisconnected) ?: return
        reconnectAttempt++
        mutable.update { it.copy(status = "${(wait + 999) / 1000} 秒后重试 · 第 $reconnectAttempt 次") }
        val generation = epoch
        reconnectJob = viewModelScope.launch {
            delay(wait)
            if (generation != epoch || manuallyDisconnected || !mutable.value.foreground || mutable.value.connected) return@launch
            reconnectJob = null
            connectInternal()
        }
    }

    private fun hostEnabled(profile: ConnectionProfile) = vault.get("host-v1:${profile.identity}") == "on"

    fun selectHost(enabled: Boolean) {
        val s = mutable.value
        if (s.connected || s.busy || !s.saved || connectionJob?.isActive == true) return
        val identity = s.profile.identity
        mutable.update { it.copy(useHost = enabled, error = null) }
        viewModelScope.launch {
            runCatching { withContext(prefsDisk) { vault.put("host-v1:$identity", if (enabled) "on" else null) } }
                .onFailure { e ->
                    mutable.update { if (it.profile.identity == identity && it.useHost == enabled) it.copy(useHost = !enabled) else it }
                    fail(e)
                }
        }
    }

    private var watch: Job? = null
    private fun watchThread(id: String) {
        watch?.cancel()
        val connection = rpc ?: return
        if (!mutable.value.useHost || !mutable.value.connected) return
        watch = viewModelScope.launch {
            try {
                connection.call("session.follow", obj("threadId" to id), timeout = 8000)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (rpc === connection && id.isNotBlank() && mutable.value.selected?.id == id)
                    mutable.update { it.copy(error = "暂时收不到新消息，请刷新会话。") }
            }
        }
    }

    fun connect() {
        reconnectAttempt = 0
        reconnectJob?.cancel(); reconnectJob = null
        connectInternal()
    }

    private fun connectInternal() {
        if (!reloadEnvironment()) return
        manuallyDisconnected = false
        if (connectionJob?.isActive == true) return
        if (mutable.value.connected) { refresh(); return }
        connectionJob = viewModelScope.launch {
            restoreJob.join()
            run {
                val generation = ++epoch
                val ssh = SshTransport()
                var openingRpc: RpcClient? = null
                transport = ssh
                mutable.update { it.copy(busy = true, error = null, status = "正在连接开发机…", challenge = null) }
                try {
                    retiringTransport?.let { check(it.awaitRetired()) { "旧连接正在清理，请稍后再试" }; retiringTransport = null }
                    val connectionDeadline = System.nanoTime() + 45_000_000_000L
                    val endpoint = if (mutable.value.useHost) com.gmch.codexremote.engines.BuiltinEndpoints.Host
                        else com.gmch.codexremote.engines.BuiltinEndpoints.Codex
                    withContext(RecoveryDeadline(connectionDeadline)) { ssh.connect(mutable.value.profile, vault, environmentStore.targetPassphrase, environmentStore.jumpPassphrase, endpoint) { stage ->
                        viewModelScope.launch {
                            if (generation == epoch && openingRpc == null && mutable.value.busy)
                                mutable.update { it.copy(status = stage) }
                        }
                    } }
                    ensureActive()
                    val connection = RpcClient(ssh.input, ssh.output, { event ->
                        withContext(Dispatchers.Main) { if (generation == epoch) handle(event) }
                    }, { error -> viewModelScope.launch {
                        if (generation == epoch) {
                            val openingHost = mutable.value.useHost && !mutable.value.connected
                            if (connectedAt != 0L && System.currentTimeMillis() - connectedAt > 60_000) reconnectAttempt = 0
                            connectedAt = 0L
                            disconnect("连接中断 · 点击刷新重连")
                            scheduleReconnect()
                            mutable.update { it.copy(error = if (openingHost)
                                "连不上电脑上的后台服务，请检查服务是否已启动"
                            else "${error.message}\n${ssh.diagnostics}".trim()) }
                        }
                    } })
                    openingRpc = connection
                    mutable.update { it.copy(status = "初始化 Codex") }
                    rpc = connection
                    val initialized = withContext(RecoveryDeadline(connectionDeadline)) { connection.initialize() }
                    ensureActive()
                    if (mutable.value.useHost) check(initialized.optInt("pockethelm") == 1) {
                        "请在开发机上更新 PocketHelm 服务，再重新连接。"
                    }
                    hostChunkedFiles = mutable.value.useHost &&
                        initialized.optJSONObject("capabilities")?.optBoolean("chunkedFileRead") == true
                    hostCompactHistory = mutable.value.useHost &&
                        initialized.optJSONObject("capabilities")?.optBoolean("compactHistory") == true
                    if (hostChunkedFiles && initialized.optJSONObject("capabilities")?.optInt("binaryMedia") == 1) {
                        media = MediaLink(mutable.value.profile, vault) {
                            environmentStore.targetPassphrase to environmentStore.jumpPassphrase
                        }
                    }
                    val journal = journal()
                    mutable.update { it.copy(status = "核对上次上传") }
                    withTimeoutOrNull(6000) { journal.cleanup(connection) }
                    queueSummary = mutable.value.useHost && initialized.optJSONObject("capabilities")?.optBoolean("blockedQueues") == true
                    ensureActive()
                    if (epoch != generation) return@launch
                    connectedAt = System.currentTimeMillis()
                    mutable.update { it.copy(connected = true, historyCached = it.selected != null, status = "已连接", version = initialized.string("userAgent"),
                        documentUpload = media != null && initialized.optJSONObject("capabilities")?.optInt("documentUpload") == 1) }
                    refreshBlocked()
                    mutable.value.selected?.let { watchThread(it.id) }
                    refreshModels(); refreshQuota()
                    recoverCurrent()
                    scheduleRefresh()
                } catch (e: HostIdentityException) {
                    if (generation == epoch) mutable.update { it.copy(challenge = e.challenge, connected = false, status = "核对 SSH 主机指纹") }
                } catch (e: CancellationException) { throw e }
                catch (t: Throwable) {
                    val label = if (mutable.value.status == "连接跳板机") "跳板机" else "开发机"
                    if (generation == epoch) {
                        val reason = if (mutable.value.useHost && openingRpc != null && t !is IllegalStateException)
                            "连不上电脑上的后台服务，请确认已启动，或在连接页关闭该开关"
                        else connectionFailureMessage(t, label)
                        mutable.update { it.copy(connected = false, status = "${it.status}失败", error = "${it.status} · $reason") }
                        if (reconnectAttempt > 0) scheduleReconnect()
                    }
                }
                finally {
                    if (!mutable.value.connected || generation != epoch) {
                        if (rpc === openingRpc) rpc = null
                        openingRpc?.close()
                        ssh.close()
                        if (generation == epoch && retiringTransport == null) retiringTransport = ssh
                    }
                    if (generation == epoch) mutable.update { it.copy(busy = false) }
                }
            }
        }
    }

    fun refresh() {
        if (!mutable.value.connected) { connect(); return }
        refreshModels(); refreshQuota()
        recoverCurrent(requestFreshRead = true)
    }

    /** Await the same list read as a scheduled refresh without blocking other controls. */
    suspend fun refreshSessions(): Boolean {
        if (!mutable.value.connected || mutable.value.selected != null) return false
        val generation = epoch
        val selection = selectionVersion
        refreshModels()
        refreshQuota()
        val read = recoverCurrent() ?: return false
        read.join()
        return !read.isCancelled && generation == epoch && selection == selectionVersion &&
            mutable.value.recoveryPhase == RecoveryPhase.Ready
    }

    fun refreshModels() {
        if (!mutable.value.connected || modelsJob?.isActive == true) return
        val generation = epoch; val account = accountVersion; val connection = client()
        val request = ++modelsRequest
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", generation, "refreshModels", account)
        modelsJob = recovery.launch("aux:refreshModels", target,
            { generation == epoch && account == accountVersion && request == modelsRequest },
            failed = { e -> mutable.update { it.copy(modelsLoading = false, modelsError = e.message) } }) {
            mutable.update { it.copy(modelsLoading = true, modelsError = null) }
            try {
                val models = mutableListOf<ModelOption>(); val cursors = mutableSetOf<String>()
                var cursor: String? = null
                do {
                    val page = connection.call("model/list", obj("limit" to 100, "includeHidden" to false, "cursor" to cursor), timeout = 15_000)
                    models += page.optJSONArray("data").objects().filter { !it.optBoolean("hidden") }.map(ModelOption::parse).filter { it.id.isNotBlank() }
                    cursor = page.string("nextCursor").ifBlank { null }
                    check(cursor == null || cursors.add(cursor)) { "模型分页游标重复" }
                } while (cursor != null)
                if (generation == epoch && account == accountVersion && request == modelsRequest) mutable.update { it.copy(models = models.distinctBy { m -> m.id }) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == epoch && account == accountVersion && request == modelsRequest) mutable.update { it.copy(modelsError = e.message ?: "模型列表暂不可用") } }
            finally { if (generation == epoch && account == accountVersion && request == modelsRequest) mutable.update { it.copy(modelsLoading = false) } }
        }
    }

    fun refreshQuota(fromEvent: Boolean = false) {
        if (!mutable.value.connected) return
        if (quotaJob?.isActive == true) {
            if (!fromEvent && quotaDeferred) { quotaJob?.cancel(); quotaJob = null }
            else { if (fromEvent && !quotaDeferred) quotaRefreshPending = true; return }
        }
        val generation = epoch; val account = accountVersion; val connection = client()
        val request = ++quotaRequest
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", generation, "refreshQuota", account)
        quotaDeferred = fromEvent
        quotaJob = recovery.launch("aux:refreshQuota", target,
            { generation == epoch && account == accountVersion && request == quotaRequest },
            failed = { e -> mutable.update { it.copy(quotaLoading = false, quotaError = e.message) } }) {
            // Notifications are sparse. Fetch an authoritative snapshot, coalescing rapid updates.
            if (fromEvent) delay((10_000L - (System.currentTimeMillis() - (mutable.value.quota?.updatedAt ?: 0))).coerceAtLeast(300))
            quotaDeferred = false
            mutable.update { it.copy(quotaLoading = true, quotaError = null) }
            try {
                val result = connection.call("account/rateLimits/read", obj("excludeResetCreditDetails" to true), timeout = 20_000)
                if (generation == epoch && account == accountVersion && request == quotaRequest) mutable.update { it.copy(quota = AccountQuota.parse(result)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == epoch && account == accountVersion && request == quotaRequest) mutable.update { it.copy(quotaError = e.message ?: "额度暂不可用") } }
            finally { if (generation == epoch && account == accountVersion && request == quotaRequest) {
                mutable.update { it.copy(quotaLoading = false) }
                if (quotaRefreshPending && mutable.value.foreground) {
                    quotaRefreshPending = false
                    viewModelScope.launch { yield(); if (generation == epoch && request == quotaRequest) { quotaJob = null; refreshQuota(fromEvent = true) } }
                }
            } }
        }
    }

    private fun acceptSettings(id: String, settings: ModelSettings) {
        settingsRevisions[id] = (settingsRevisions[id] ?: 0) + 1
        mutable.update { state -> state.copy(
            modelSettings = if (state.selected?.id == id) settings else state.modelSettings,
            settingsNotice = if (state.selected?.id == id) null else state.settingsNotice,
            selected = state.selected?.let { if (it.id == id) it.copy(model = settings.model) else it },
            sessions = state.sessions.map { if (it.id == id) it.copy(model = settings.model) else it }) }
    }

    private suspend fun resumeSettings(id: String, connection: RpcClient = client()): CodexAttachment {
        val generation = epoch; val selection = selectionVersion
        val adapter = sessionClient(connection)
        return adapter.attach(adapter.session(id)) { settings ->
            withContext(Dispatchers.Main) {
                if (generation == epoch && selection == selectionVersion && mutable.value.selected?.id == id) acceptSettings(id, settings)
            }
        }
    }

    fun prepareModelSettings(id: String, force: Boolean = false) {
        refreshModels()
        if (mutable.value.connected && (force || mutable.value.modelSettings?.confirmed != true)) action {
            if (mutable.value.selected?.id == id) resumeSettings(id)
        }
    }

    fun updateModelSettings(id: String, choice: ModelSettings) {
        val generation = epoch; val selection = selectionVersion
        action {
            check(generation == epoch && selection == selectionVersion && mutable.value.selected?.id == id) { "会话已切换，请重新选择" }
            val params = choice.request(id, mutable.value.models)
            if (mutable.value.modelSettings?.confirmed != true) resumeSettings(id)
            check(generation == epoch && selection == selectionVersion && mutable.value.selected?.id == id) { "会话已切换，未修改设置" }
            if (mutable.value.modelSettings == choice) return@action
            val revision = settingsRevisions[id] ?: 0
            mutable.update { it.copy(settingsNotice = null) }
            try {
                client().call("thread/settings/update", params)
                withTimeout(5000) {
                    state.first { ui -> generation != epoch || selection != selectionVersion ||
                        ((settingsRevisions[id] ?: 0) > revision && choice.matchesConfirmed(ui.modelSettings)) }
                }
                if (generation == epoch && selection == selectionVersion) mutable.update {
                    if (choice.matchesConfirmed(it.modelSettings)) it.copy(settingsNotice = "已保存，下条消息生效")
                    else it.copy(settingsNotice = "其他设备改了设置，请再确认一次。")
                }
            } catch (e: RpcException) { throw e }
            catch (e: Exception) {
                if (generation == epoch && selection == selectionVersion) mutable.update {
                    it.copy(modelSettings = it.modelSettings?.copy(confirmed = false), settingsNotice = "保存状态未确认，请刷新查看", error = null)
                }
                throw e
            }
        }
    }
    private fun checkLatestTurn(session: SessionInfo) {
        if (mutable.value.historyLoading || !mutable.value.foreground || !mutable.value.connected) return
        val scope = RequestScope(epoch, selectionVersion, session.id)
        val adapter = sessionClient()
        fun current() = mutable.value.foreground && mutable.value.connected &&
            scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id)
        recovery.launch("head", RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            "head:${session.id}", selectionVersion), ::current, failed = { /* Keep readable history. */ }) {
            val last = adapter.latestTurn(adapter.session(session.id), timeout = 8_000)
            if (!current() || mutable.value.historyLoading) return@launch
            val live = mutable.value.selected ?: return@launch
            val buffer = workspace.known(session.id)
            if (last?.id.orEmpty() != buffer?.turnId.orEmpty() || last?.status.orEmpty() != live.lastTurnStatus ||
                (live.runtime == "active") != (last?.status == "inProgress") || mutable.value.historyCached ||
                (last?.status == "inProgress" && live.activeTurnId != last.id)) recoverCurrent()
        }
    }

    private fun scheduleRefresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (isActive) {
                delay(20_000)
                if (mutable.value.connected && mutable.value.foreground && !mutable.value.busy) {
                    val session = mutable.value.selected
                    if (session == null) recoverCurrent() else checkLatestTurn(session)
                }
            }
        }
    }

    /** One list-refresh pass. Cancellation (lock screen, tab switch, reconnect rebuild)
     *  while the RPC is suspended is rethrown, never surfaced via fail() — this is the
     *  exact path that leaked "StandaloneCoroutine was cancelled" (implementation
     *  review R6/R10 rounds). */
    internal suspend fun refreshTick() {
        try { loadSessions(false) }
        catch (e: CancellationException) { throw e }
        catch (t: Throwable) { fail(t) }
    }

    private suspend fun loadSessions(more: Boolean) {
        val connection = client()
        val generation = epoch
        val request = ++listVersion
        val reader = sessionClient(connection)
        val state = mutable.value
        val window = readDirectoryWindow(DirectoryWindow(state.sessions, state.cursor, loadedPages), more) { cursor ->
            val page = reader.sessions(SessionQuery(reader.cursor(cursor), 30))
            page.items.map { it.native } to page.next?.token
        }
        if (generation != epoch || request != listVersion) return
        val previous = mutable.value.sessions.associateBy { it.id }
        loadedPages = window.pages
        val base = window.sessions.map { session ->
            val old = previous[session.id]
            if (old != null && old.updatedAt == session.updatedAt && old.runtime == session.runtime)
                session.copy(lastTurnStatus = old.lastTurnStatus, activeTurnId = old.activeTurnId) else session
        }
        listSyncedAt = System.currentTimeMillis()
        // Publish the first RPC immediately. Slow per-session status queries never block navigation.
        mutable.update { state ->
            val protected = state.approvals.mapTo(mutableSetOf()) { it.threadId } + state.pendingSessions +
                state.prompts.map { it.threadId }
            val keep = state.sessions.filter { it.runtime == "active" || it.id in protected }
            val merged = base + keep
            state.copy(sessions = merged.distinctBy { it.id }, sessionsCached = false, cursor = window.cursor,
                lastSync = listSyncedAt)
        }
        refreshSessionStatuses(base, connection, generation, request)
    }

    private fun refreshSessionStatuses(base: List<SessionInfo> = mutable.value.sessions,
        connection: RpcClient = client(), generation: Int = epoch, request: Int = listVersion) {
        statusJob?.cancel()
        statusJob = recovery.launch("aux:session-status",
            RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", generation, "session-status", request),
            { generation == epoch && request == listVersion }, failed = { /* Base list remains available. */ }) {
            val semaphore = Semaphore(1)
            coroutineScope {
            base.filter { it.lastTurnStatus.isBlank() || it.runtime == "active" }.map { session -> launch {
                semaphore.withPermit {
                    val revision = sync.turnRevision(session.id)
                    try {
                        val reader = sessionClient(connection)
                        val last = reader.latestTurn(reader.session(session.id), timeout = 10_000)
                        if (generation == epoch && request == listVersion && revision == (sync.turnRevision(session.id)))
                            mutable.update { state -> state.copy(sessions = state.sessions.map { current ->
                                if (current.id == session.id && current.updatedAt == session.updatedAt) current.copy(
                                    lastTurnStatus = last?.status.orEmpty(),
                                    activeTurnId = if (current.runtime == "active" && last?.status == "inProgress") last.id else "")
                                else current
                            }) }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Base metadata remains usable. */ }
                }
            } }.joinAll()
            }
        }
    }
    internal suspend fun searchSessions(query: String, cursor: SearchCursor?): SearchPage {
        val connection = client()
        val reader = sessionClient(connection)
        val page = withContext(RecoveryDeadline(System.nanoTime() + 30_000_000_000L)) {
            reader.search(query, cursor)
        }
        check(connection === rpc) { "连接已更换，请重新搜索" }
        return page
    }

    fun moreSessions() = action { if (mutable.value.cursor != null) loadSessions(true) }

    fun refreshProjects() {
        if (!mutable.value.connected) return
        val generation = epoch
        val reader = sessionClient()
        recovery.launch("projects", RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", generation, "projects"),
            { generation == epoch }, failed = { e -> mutable.update { it.copy(projectsError = e.message ?: "无法读取项目") } }) {
            val projects = reader.projects()
            if (generation != epoch) return@launch
            projectsSyncedAt = System.currentTimeMillis()
            mutable.update { it.copy(projects = projects.projects.map { p -> p.path }, projectsError = null) }
        }
    }

    fun openThread(session: SessionInfo) {
        photoCache.cancelPending()
        flushDraft()
        lastLiveEventAt = 0L
        lastLiveEventThreadId = ""
        pauseRecovery()
        editorRead?.cancel()
        val selection = ++selectionVersion
        discardAttachmentDraft("切换会话")
        val id = session.id
        val profile = mutable.value.profile
        val key = OutgoingKey(profile.identity, id)
        val buffer = workspace.thread(id)
        val protected = mutable.value.approvals.mapTo(mutableSetOf()) { it.threadId }
        workspace.trim(id, protected)
        val inFlight = key in submitting
        mutable.update { it.copy(selected = session, replacing = false, tab = 0, items = buffer.items.values.toList(),
            historyCached = mutable.value.connected || buffer.items.isNotEmpty(), historyCursor = buffer.cursor, queue = buffer.queue, handoffs = emptyList(),
            queueError = null, diff = buffer.diff, previousDiffs = buffer.previousDiffs, stopping = buffer.stopping != null,
            modelSettings = null, settingsNotice = null, historyLoading = it.connected,
            historyError = if (it.connected) null else "已离线，连接后会加载最新消息。",
            draft = "", draftRevision = "", editorLoading = true, editorError = null, recoveredQueue = null, uncertain = null, sending = inFlight,
            outgoing = outgoingBySession[key].orEmpty().toList()) }
        fun current() = selectionVersion == selection && mutable.value.profile == profile
        readEditor(id)
        if (mutable.value.saved && buffer.items.isEmpty()) viewModelScope.launch {
            val cached = runCatching { windows.read(profile.resumeIdentity, id) }.getOrNull() ?: return@launch
            if (!current() || buffer.items.isNotEmpty() || (!mutable.value.historyLoading && mutable.value.connected)) return@launch
            if (buffer.restoreWindow(cached.items))
                mutable.update { it.copy(items = cached.items, historyCached = true) }
        }
        if (mutable.value.connected) {
            watchThread(session.id)
            recoverCurrent()
        }
    }
    private fun readEditor(id: String) {
        val selection = selectionVersion
        val profile = mutable.value.profile
        val key = OutgoingKey(profile.identity, id)
        fun current() = selectionVersion == selection && mutable.value.profile == profile && mutable.value.selected?.id == id
        val location = address(id)
        editorRead = viewModelScope.launch {
            try {
                persistDraft(location)?.await()?.getOrThrow()
                val editor = editors.load(location)
                if (!current()) return@launch
                mutable.update { state -> state.copy(
                    draft = if (state.draftRevision.isBlank()) editor.text else state.draft,
                    draftRevision = state.draftRevision.ifBlank { editor.revision },
                    attachments = editor.attachments,
                    error = if (editor.expired) "部分图片草稿已过期，请检查后再发送" else state.error,
                    editorLoading = false, editorError = null, uncertain = editor.pending, recoveredQueue = editor.recovered,
                    pendingSessions = if (editor.pending != null) state.pendingSessions + id else state.pendingSessions - id) }
                editor.pending?.let {
                    val restored = CodexSubmission.restore(it)
                    protectedIds.addAll(restored.attachmentIds)
                    if (restored.clientId.isNotBlank() && outgoingBySession[key].orEmpty().none { row -> row.clientId == restored.clientId }) {
                        val label = listOf(restored.text, List(restored.attachmentIds.size) { "[图片]" }.joinToString(" "))
                            .filter(String::isNotBlank).joinToString(" ")
                        addOutgoing(key, OutgoingMessage(id, restored.clientId, label, OutgoingState.UNCERTAIN,
                            createdAt = restored.submittedAt, photos = restored.photos, queueIntent = restored.queued))
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) mutable.update { it.copy(editorLoading = false, editorError = "草稿加载失败") }
            }
        }
    }

    fun retryEditor() {
        val state = mutable.value
        val id = state.selected?.id ?: return
        if (state.editorLoading || state.editorError == null || state.sending) return
        mutable.update { it.copy(editorLoading = true) }
        readEditor(id)
        recoverCurrent(requestFreshRead = true)
    }

    fun forgetRecoveredQueue(expected: String) = command {
        val id = mutable.value.selected?.id ?: return@command
        if (mutable.value.recoveredQueue?.string("clientId") != expected) return@command
        editors.forgetRecovery(address(id), expected)
        mutable.update {
            if (it.selected?.id == id && it.recoveredQueue?.string("clientId") == expected)
                it.copy(recoveredQueue = null) else it
        }
    }

    fun retryHistory() { recoverCurrent(requestFreshRead = true) }
    fun back() {
        photoCache.cancelPending()
        flushDraft()
        lastLiveEventAt = 0L
        lastLiveEventThreadId = ""
        watchThread("")
        pauseRecovery()
        selectionVersion++
        editorRead?.cancel()
        discardAttachmentDraft("返回列表")
        mutable.update { it.copy(selected = null, replacing = false, items = emptyList(), queue = emptyList(), handoffs = emptyList(), queueError = null,
            draft = "", draftRevision = "", editorLoading = false, editorError = null, recoveredQueue = null, uncertain = null, diff = "", previousDiffs = emptyMap(),
            stopping = false, historyLoading = false, historyError = null, sending = false, outgoing = emptyList()) }
    }

    fun moreHistory() = sync.moreHistory()
    fun retryQueue() = sync.retryQueue()

    internal fun createThread(cwd: String, name: String, mode: AccessMode = AccessMode.Full) = action {
        val created = try {
            sessionClient().createWithAccess(EngineCreateRequest(UUID.randomUUID().toString(), cwd, name), mode)
        } catch (e: EngineCreationUnconfirmed) {
            val ref = e.session ?: throw e
            val known = SessionInfo(ref.nativeId, "新会话", cwd, "", "idle", System.currentTimeMillis() / 1000)
            mutable.update { it.copy(sessions = (listOf(known) + it.sessions).distinctBy { row -> row.id }) }
            openThread(known)
            mutable.update { it.copy(error = "会话已创建，请检查名称和权限，不用重新创建。") }
            return@action
        }
        val session = created.session.native
        photoCache.cancelPending()
        flushDraft()
        lastLiveEventAt = 0L
        lastLiveEventThreadId = ""
        pauseRecovery(); editorRead?.cancel(); selectionVersion++
        discardAttachmentDraft("新建会话")
        workspace.thread(session.id)
        mutable.update { it.copy(recoveryPhase = RecoveryPhase.Ready, selected = session, replacing = false,
            sessions = (listOf(session) + it.sessions).distinctBy { row -> row.id }, items = emptyList(), queue = emptyList(), handoffs = emptyList(),
            historyCursor = null, draft = "", draftRevision = "", editorLoading = false, editorError = null, recoveredQueue = null, uncertain = null,
            diff = "", previousDiffs = emptyMap(), stopping = false, queueError = null, tab = 0, modelSettings = created.settings, settingsNotice = null,
            historyLoading = false, historyError = null, historyCached = false, sending = false, outgoing = emptyList()) }
        watchThread(session.id)
        loadSessions(false)
    }
    internal fun operations(session: SessionInfo): com.gmch.codexremote.engines.codex.ThreadOperations {
        val scope = attachmentScope()
        val connection = client()
        return com.gmch.codexremote.engines.codex.ThreadOperations(connection, session) {
            scope == attachmentScope() && connection === rpc && mutable.value.selected?.id == session.id
        }
    }

    internal fun confirmMode(session: SessionInfo, settings: ModelSettings) {
        if (mutable.value.selected?.id == session.id) acceptSettings(session.id, settings)
    }

    internal fun showFork(session: SessionInfo) {
        mutable.update { it.copy(sessions = (listOf(session) + it.sessions).distinctBy { row -> row.id }) }
        openThread(session)
    }

    internal suspend fun uploadDocument(uri: Uri, owner: String) {
        val state = mutable.value
        check(owner == attachmentScope() && state.documentUpload && state.connected)
        val resolver = getApplication<Application>().contentResolver
        val (name, bytes) = withContext(Dispatchers.IO) { readDocument(resolver, uri) }
        check(owner == attachmentScope())
        // Cancellation closes this dedicated channel without interrupting image reads.
        val link = MediaLink(state.profile, vault) {
            environmentStore.targetPassphrase to environmentStore.jumpPassphrase
        }
        val path = coroutineScope {
            val upload = async { link.uploadDocument(name, bytes) }
            try { upload.await() } finally { link.close() }
        }
        check(owner == attachmentScope() && !mutable.value.editorLoading && mutable.value.editorError == null)
        appendDraft("@$path")
    }

    internal fun appendDraft(text: String) {
        val s = mutable.value
        if (s.selected == null || s.editorLoading || s.editorError != null) return
        draft(listOf(s.draft, text).filter(String::isNotEmpty).joinToString("\n\n"))
    }

    internal fun quoteChange(file: ReviewFile, index: Int): Boolean {
        val s = mutable.value
        if (file.file.truncated || file !in reviewFiles(s.items) || s.historyCached || s.editorLoading || s.editorError != null) return false
        appendDraft(file.citation(index))
        return true
    }

    internal suspend fun hydrateFileChange(itemId: String, turnId: String): List<FilePatch> {
        val scope = attachmentScope()
        val id = checkNotNull(mutable.value.selected).id
        val buffer = workspace.thread(id)
        val existing = checkNotNull(buffer.items[itemId]) { "改动已不可用" }
        check(existing.kind == "fileChange" && existing.turnId == turnId)
        val (patches, fullText) = sessionClient().fullFileChanges(id, turnId, itemId, existing)
        check(scope == attachmentScope() && existing == buffer.items[itemId]) { "改动已更新，请重新读取" }
        run {
            val hydrated = existing.copy(text = boundedText(fullText),
                originalLength = if (fullText.length > MAX_ITEM_TEXT) fullText.length else 0, files = patches)
            buffer.item(hydrated, null)
            mutable.update { it.copy(items = buffer.items.values.toList()) }
        }
        return patches
    }

    internal fun preparePlan(item: TimelineItem) = action {
        val s = mutable.value
        val id = s.selected?.id ?: return@action
        val scope = attachmentScope()
        check(!s.historyCached && s.selected.runtime != "active" && item in s.items && item.kind == "plan")
        val prompt = client().call("thread/prepareApprovedPlan", obj("threadId" to id, "markdown" to item.text))
            .getString("prompt")
        check(scope == attachmentScope() && item in mutable.value.items) { "计划已变化，请重新确认" }
        appendDraft(prompt)
    }

    fun draft(text: String) {
        val id = mutable.value.selected?.id ?: return
        val revision = UUID.randomUUID().toString()
        val key = address(id)
        mutable.update { it.copy(draft = text, draftRevision = revision) }
        dirtyDrafts[key] = DraftWrite(text, revision)
        draftTimer?.cancel()
        draftTimer = viewModelScope.launch {
            delay(400)
            persistDraft(key)
        }
    }

    private fun persistDraft(key: CodexEditorStore.Address): Deferred<Result<Unit>>? {
        val draft = dirtyDrafts[key] ?: return null
        draft.write?.let { return it }
        val task = draftWriter.async(start = CoroutineStart.LAZY) {
            val result = runCatching { editors.edit(key, draft.text, draft.revision) }
            if (dirtyDrafts[key] === draft) {
                if (result.isSuccess) dirtyDrafts.remove(key)
                else {
                    draft.write = null
                    fail(result.exceptionOrNull()!!)
                }
            }
            result
        }
        draft.write = task
        task.start()
        return task
    }

    private fun flushDraft(): Deferred<Result<Unit>>? {
        draftTimer?.cancel()
        draftTimer = null
        return mutable.value.selected?.id?.let { persistDraft(address(it)) }
    }

    private suspend fun flushDraftNow() {
        flushDraft()?.await()?.getOrThrow()
    }

    /** Picks one image, decodes/normalizes it off the main thread, appends to the batch.
     *  The pick is bound to its scope: a late result after a session switch, reconnect or
     *  another pick is dropped, never appended into whatever is on screen now. */
    // External activities may outlive an SSH connection, but must never cross conversations.
    fun draftOwner(): String = "${mutable.value.profile.identity}:$selectionVersion:${mutable.value.selected?.id}"

    fun attachmentScope(): String = "${epoch}:${selectionVersion}:${mutable.value.selected?.id}"

    internal fun photoLoader(replyPaths: ReplyImagePaths? = null): PhotoLoader {
        val cache = photoCache
        val scope = attachmentScope()
        val connection = rpc
        val link = media
        val environment = mutable.value.profile.identity
        suspend fun fetch(key: String, side: Int): ByteArray? {
            if (scope != attachmentScope() || connection == null || connection !== rpc || !mutable.value.connected)
                return null
            return withContext(RecoveryDeadline(System.nanoTime() + 23_000_000_000L)) {
                val reader = sessionClient(connection)
                val bytes = if (replyPaths == null) reader.readPhoto(key, side) else {
                    val digest = replyPaths.exportDigest(key)
                    if (link != null && side > 0) {
                        val file = reader.fileInfo(replyPaths, key, true)
                        if (scope != attachmentScope()) return@withContext null
                        val root = checkNotNull(replyPaths.rootOf(key, true))
                        val token = com.gmch.codexremote.data.digestParts(environment, file.version, side.toString())
                        cache.read("preview:$token") {
                            previews.read(token) ?: link.bytes(file, root, side, digest, ImagePolicy.OUTPUT_MAX_BYTES)
                                .also { previews.put(token, it) }
                        }
                    } else if (digest == null) {
                        val file = reader.fileInfo(replyPaths, key, true)
                        if (scope != attachmentScope()) return@withContext null
                        cache.read("reply:${file.version}") {
                            if (hostChunkedFiles) reader.readChunkedBytes(replyPaths, file, ImagePolicy.OUTPUT_MAX_BYTES, true)
                            else reader.bytes(file, ImagePolicy.OUTPUT_MAX_BYTES)
                        }
                    } else cache.read("export:$scope:$digest") {
                        reader.readReplyImage(replyPaths, key)
                    }
                }
                bytes?.takeIf { scope == attachmentScope() && connection === rpc }
            }
        }
        return { clientId, index, id, side ->
            if (replyPaths == null) cache.load(clientId, index, id, if (link == null) 0 else side) { fetch(it, side) }
            else if (!replyPaths.allows(id)) null
            else fetch(id, side)
        }
    }

    internal suspend fun readFullMessage(item: TimelineItem): String {
        val scope = attachmentScope()
        val id = checkNotNull(mutable.value.selected).id
        val result = sessionClient().fullItem(id, item)
        check(scope == attachmentScope())
        return result
    }

    internal suspend fun fileInfo(path: String): RemoteFile {
        val state = mutable.value
        val paths = ReplyImagePaths(state.profile.root, checkNotNull(state.selected).cwd)
        val scope = attachmentScope()
        val info = sessionClient().fileInfo(paths, path, paths.allows(path))
        check(scope == attachmentScope())
        return info
    }

    internal suspend fun readFile(file: RemoteFile, limit: Long): ByteArray {
        val state = mutable.value
        val paths = ReplyImagePaths(state.profile.root, checkNotNull(state.selected).cwd)
        val scope = attachmentScope()
        val data = if (hostChunkedFiles) {
            sessionClient().readChunkedBytes(paths, file, limit, paths.allows(file.path))
                ?: error("文件已更新或超限，请重新打开")
        } else {
            check(file == fileInfo(file.path)) { "文件已更新，请重新打开" }
            sessionClient().bytes(file, limit) ?: error("文件超限或内容已变化")
        }
        check(scope == attachmentScope())
        return data
    }

    internal suspend fun downloadFileToLocal(file: RemoteFile, target: java.io.File, limit: Long) {
        val state = mutable.value
        val paths = ReplyImagePaths(state.profile.root, checkNotNull(state.selected).cwd)
        val scope = attachmentScope()
        if (!hostChunkedFiles) check(file == fileInfo(file.path)) { "文件已更新，请重新打开" }
        sessionClient().downloadToFile(paths, file, target, limit, paths.allows(file.path))
        check(scope == attachmentScope())
    }

    fun addAttachment(uri: Uri, displayName: String, mime: String?, scope: String = attachmentScope()) {
        val sessionSuffix = "$selectionVersion:${mutable.value.selected?.id}"
        if (scope != attachmentScope() && scope.substringAfter(':') != sessionSuffix) return
        if (mutable.value.attachmentsBusy) return
        if (mutable.value.attachments.size >= ImagePolicy.MESSAGE_MAX) {
            mutable.update { it.copy(error = "一条消息最多 ${ImagePolicy.MESSAGE_MAX} 张图片") }
            return
        }
        val selection = selectionVersion
        val sessionId = mutable.value.selected?.id ?: return
        val location = address(sessionId)
        val serial = attachmentSerial.incrementAndGet()
        mutable.update { it.copy(attachmentsBusy = true, error = null) }
        viewModelScope.launch {
            val processed = withContext(Dispatchers.IO) { imageProcessor.process(uri, displayName, mime) }
            // Only this pick may clear its own busy flag (the entry gate rejects parallel
            // picks), but appending additionally requires the same open session selection.
            if (attachmentSerial.get() != serial) return@launch
            val image = processed.getOrNull()
            if (image != null) {
                try { editors.addPhoto(location, image) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (attachmentSerial.get() == serial) mutable.update { it.copy(attachmentsBusy = false, error = "图片草稿保存失败，请重选") }
                    return@launch
                }
            }
            if (attachmentSerial.get() != serial) return@launch
            mutable.update { state ->
                if (selectionVersion != selection || state.selected?.id != sessionId)
                    state.copy(attachmentsBusy = false)  // late result for a dead scope: drop it
                else {
                    val value = processed.getOrElse { e ->
                        return@update state.copy(attachmentsBusy = false, error = e.message ?: "图片处理失败")
                    }
                    if (state.attachments.size >= ImagePolicy.MESSAGE_MAX)
                        state.copy(attachmentsBusy = false, error = "一条消息最多 ${ImagePolicy.MESSAGE_MAX} 张图片")
                    else state.copy(attachments = state.attachments + value, attachmentsBusy = false)
                }
            }
        }
    }

    fun retryPhoto(id: String) = command {
        val s = mutable.value
        if (!s.connected || s.failedPhoto != id || s.attachmentsBusy || s.sending || s.busy || s.uncertain != null) return@command
        val image = s.attachments.find { it.id == id } ?: return@command
        val scope = attachmentScope()
        val connection = client()
        val journal = journal()
        mutable.update { it.copy(attachmentsBusy = true, uploadStatus = "正在重新上传图片", error = null) }
        try {
            if (id !in protectedIds) journal.beforeUpload(id)
            if (scope != attachmentScope()) return@command
            val path = sessionClient(connection).upload(image)
            if (scope != attachmentScope()) {
                if (rpc === connection) journal.cleanup(connection, setOf(id))
                return@command
            }
            writtenFiles[id] = path
            mutable.update { it.copy(failedPhoto = null) }
        } finally {
            if (scope == attachmentScope()) mutable.update { it.copy(attachmentsBusy = false, uploadStatus = null) }
        }
    }

    /** Removes a draft attachment. Files of dispatched (or dispatched-but-unsettled)
     *  batches may already be referenced by the server and are never deleted; unsent
     *  written files are removed exactly. */
    fun removeAttachment(id: String) = action {
        if (mutable.value.sending) return@action
        mutable.value.attachments.firstOrNull { it.id == id } ?: return@action
        val session = mutable.value.selected?.id ?: return@action
        editors.removePhoto(address(session), id)
        if (mutable.value.selected?.id != session) return@action
        mutable.update { it.copy(attachments = it.attachments.filterNot { a -> a.id == id },
            failedPhoto = it.failedPhoto?.takeUnless { failed -> failed == id }, error = null) }
        if (id in protectedIds) return@action
        writtenFiles.remove(id)
        rpc?.let { journal().cleanup(it, setOf(id)) }
    }

    /** Only release the current UI references. The encrypted draft stays with its thread. */
    private fun discardAttachmentDraft(@Suppress("UNUSED_PARAMETER") reason: String) {
        attachmentSerial.incrementAndGet()
        val doomed = writtenFiles.keys.filterNot { it in protectedIds || it in inFlightAttachments }.toSet()
        writtenFiles.keys.removeAll(doomed)
        mutable.update { it.copy(attachments = emptyList(), attachmentsBusy = false, uploadStatus = null, failedPhoto = null) }
        val connection = rpc ?: return
        if (doomed.isEmpty()) return
        val journal = journal()
        viewModelScope.launch { journal.cleanup(connection, doomed) }
    }

    /** Commands capture the selection at the tap. A slow read/write in another thread never
     * owns the interrupt/approval path. Only the transport serializes individual frames. */
    private fun command(block: suspend () -> Unit): Job {
        val generation = epoch
        val selection = selectionVersion
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == epoch && selection == selectionVersion) fail(e) }
            finally { actionJobs.remove(job) }
        }
        actionJobs.add(job)
        job.start()
        return job
    }

    fun send(steer: Boolean = false,
        expected: SessionInfo? = mutable.value.selected, stopFirst: Boolean = false) = command {
        val initial = mutable.value.selected ?: return@command
        if (initial.id != expected?.id) return@command
        val selected = if (stopFirst) {
            check(!steer && initial.activeTurnId == expected.activeTurnId && mutable.value.canReplaceTurn()) {
                "任务或队列已变化，请重新选择"
            }
            awaitStoppedDraft(initial)
        } else initial
        // Ordinary sends respect older queued work. A verified replacement starts a new turn.
        val intent = when {
            stopFirst -> MessageDelivery.Start
            steer -> MessageDelivery.Steer
            else -> MessageDelivery.Queue
        }
        fun checkTarget() {
            val state = mutable.value
            check(state.selected?.id == expected.id && state.connected) { "会话已切换，草稿已保留" }
            if (stopFirst) check(state.selected.runtime == "idle" && state.queue.isEmpty() && state.queueError == null) {
                "已有新任务或队列发生变化，草稿未发送"
            }
            if (steer) check(state.selected.activeTurnId == expected.activeTurnId) { "当前回合已变化，草稿已保留" }
            validateCodexIntent(intent, checkNotNull(state.selected), expected.activeTurnId,
                state.stopping, state.historyCached)
        }
        checkTarget()
        val selection = selectionVersion
        val generation = epoch
        val env = mutable.value.profile.identity
        val key = OutgoingKey(env, selected.id)
        val location = address(selected.id)
        if (key in submitting || mutable.value.sending) return@command
        mutable.value.deliveryBlock()?.let { error(it) }
        val text = mutable.value.draft
        val attachments = mutable.value.attachments
        check(!staleCitation(text, mutable.value.items)) { "引用的代码改动已过期，请删掉或重新引用" }
        val clientId = UUID.randomUUID().toString()
        val submittedAt = System.currentTimeMillis()
        val submission = CodexSubmission(clientId, text, mutable.value.draftRevision,
            attachments.mapTo(linkedSetOf()) { it.id }, submittedAt, queued = intent == MessageDelivery.Queue)
        val buffer = workspace.thread(selected.id)
        photoCache.remember(clientId, attachments)
        val uploadJournal = journal()
        var uploading: String? = null
        val request = CodexDispatch(submission, selected, attachments, intent, editors, location, uploadJournal)
        submitting[key] = clientId
        inFlightAttachments.addAll(submission.attachmentIds)
        addOutgoing(key, request.bubble(mutable.value.items))
        mutable.update { it.copy(sending = true, error = null, failedPhoto = null, uploadStatus = null, attachmentsBusy = attachments.isNotEmpty()) }
        try {
            flushDraftNow()
            val connection = client()
            val sender = sessionClient(connection)
            val attachment = resumeSettings(selected.id, connection)
            val turnStamp = buffer.revision
            val sent = request.send(sender, attachment,
                {
                    if (generation != epoch || selection != selectionVersion || rpc !== connection) false
                    else {
                        checkTarget()
                        check(!staleCitation(text, mutable.value.items)) { "补丁发生变化，请重新选择引用" }
                        check(attachments.isEmpty() || mutable.value.imageCapability() != false) { "当前模型不支持图片" }
                        true
                    }
                }, writtenFiles, protectedIds, progress = { index ->
                    uploading = attachments[index - 1].id
                    if (generation == epoch && selection == selectionVersion)
                        mutable.update { it.copy(uploadStatus = "正在上传图片 $index / ${attachments.size}") }
                }) {
                mutable.update { it.copy(uploadStatus = null, uncertain = submission.receipt(), pendingSessions = it.pendingSessions + selected.id) }
                protectedIds.addAll(submission.attachmentIds)
            }
            if (generation == epoch && submitting[key] == clientId) {
                if (sent.runId.isNotBlank() && buffer.revision == turnStamp)
                    sync.acceptTurn(selected.id, sent.runId, "inProgress")
                sent.queued?.let { row ->
                    buffer.queued(QueuedMessage(row.id, row.clientId, row.text, row.photos, row.hostRevision, row.hostState))
                    if (mutable.value.selected?.id == selected.id) mutable.update { it.copy(queue = buffer.queue) }
                }
            }
            // The receipt states what the server did with the submission, not that the model
            // has read it; the bubble stays until history or the queue reconciles it by id.
            val (settled, ack) = when (sent.delivery) {
                ReceiptDelivery.Steered -> OutgoingState.ACCEPTED to "已插入"
                ReceiptDelivery.Queued -> OutgoingState.QUEUED to "已排队"
                ReceiptDelivery.Accepted -> OutgoingState.ACCEPTED to "已接收"
            }
            updateOutgoing(key, clientId) { it.copy(state = settled, receipt = ack) }
            resolveSubmission(key, location, submission, delivered = true)
            writtenFiles.keys.removeAll(submission.attachmentIds)
        } catch (e: Exception) {
            if (request.definitelyUnsent(e)) {
                if (generation == epoch && selection == selectionVersion && uploading != null && uploading !in writtenFiles)
                    mutable.update { it.copy(failedPhoto = uploading) }
                if (selection != selectionVersion && generation == epoch) {
                    val connection = rpc
                    if (connection != null) viewModelScope.launch { uploadJournal.cleanup(connection, submission.attachmentIds) }
                }
                if (request.phase != CodexDispatch.Phase.Preparing) withContext(NonCancellable) {
                    resolveSubmission(key, location, submission, delivered = false)
                }
                updateOutgoing(key, clientId) { it.copy(state = OutgoingState.FAILED) }
            } else if (request.phase == CodexDispatch.Phase.Dispatched) markOutgoingUncertain(key, clientId)
            if (submitting[key] == clientId || e is CancellationException) throw e
        } finally {
            if (generation == epoch) inFlightAttachments.removeAll(submission.attachmentIds)
            if (generation == epoch && submitting.remove(key, clientId)) {
                if (mutable.value.selected?.id == selected.id)
                    mutable.update { it.copy(sending = false, uploadStatus = null,
                        attachmentsBusy = if (selection == selectionVersion) false else it.attachmentsBusy) }
            }
        }
        if (generation == epoch && mutable.value.selected?.id == selected.id && mutable.value.foreground) {
            recoverCurrent(requestFreshRead = true)
        }
    }

    private suspend fun resolveSubmission(key: OutgoingKey, location: CodexEditorStore.Address,
        submission: CodexSubmission, delivered: Boolean) {
        // Ensure any draft typed during send() reaches disk before editors.resolve() checks ownsDraft.
        if (mutable.value.selected?.id == key.sessionId) flushDraftNow()
        val archived = editors.resolve(location, submission, delivered)
        if (mutable.value.selected?.id == key.sessionId && mutable.value.editorLoading) editorRead?.join()
        val released = delivered && submitting.remove(key, submission.clientId)
        mutable.update { state ->
            if (state.profile.identity != key.env) return@update state
            if (state.selected?.id != key.sessionId) return@update if (key in submitting) state
                else state.copy(pendingSessions = state.pendingSessions - key.sessionId)
            if (state.uncertain?.string("clientId") != submission.clientId)
                return@update if (released) state.copy(sending = false, uploadStatus = null) else state
            val clear = delivered && submission.ownsDraft(state.draft, state.draftRevision)
            state.copy(uncertain = null, pendingSessions = state.pendingSessions - key.sessionId,
                recoveredQueue = if (archived) state.uncertain else state.recoveredQueue,
                sending = if (released) false else state.sending, uploadStatus = if (released) null else state.uploadStatus,
                attachmentsBusy = if (released && !submission.fromQueue && submission.attachmentIds.isNotEmpty()) false else state.attachmentsBusy,
                draft = if (clear) "" else state.draft,
                draftRevision = if (clear) "" else state.draftRevision,
                attachments = if (delivered) submission.remaining(state.attachments) else state.attachments)
        }
    }

    private fun publishOutgoing(key: OutgoingKey) {
        if (mutable.value.profile.identity == key.env && mutable.value.selected?.id == key.sessionId)
            mutable.update { it.copy(outgoing = (outgoingBySession[key] ?: emptyList()).toList()) }
    }

    private fun addOutgoing(key: OutgoingKey, message: OutgoingMessage) = outgoingLedger.add(key, message)
    private fun updateOutgoing(key: OutgoingKey, clientId: String, transform: (OutgoingMessage) -> OutgoingMessage) =
        outgoingLedger.update(key, clientId, transform)

    fun dismissFailed(message: OutgoingMessage) {
        if (mutable.value.selected?.id != message.sessionId) return
        val key = OutgoingKey(mutable.value.profile.identity, message.sessionId)
        val current = outgoingBySession[key]?.find { it.clientId == message.clientId } ?: return
        if (current.state == OutgoingState.FAILED) removeOutgoing(key, current.clientId)
    }

    private fun removeOutgoing(key: OutgoingKey, clientId: String?) = outgoingLedger.remove(key, clientId)
    private fun markOutgoingUncertain(key: OutgoingKey, clientId: String? = null) = outgoingLedger.uncertain(key, clientId)

    private fun recoverReceipts(id: String) = sync.recoverReceipts(id)

    private suspend fun reconcilePending(id: String, confirmedIds: Set<String> = emptySet()) {
        val state = mutable.value
        if (state.selected?.id != id) return
        val submission = state.uncertain?.let(CodexSubmission::restore) ?: return
        if (submission.confirmed(timeline.values, state.queue, confirmedIds))
            resolveSubmission(OutgoingKey(state.profile.identity, id), address(id), submission, delivered = true)
    }

    fun clearUncertain(expected: String? = mutable.value.uncertain?.string("clientId")) = command {
        val state = mutable.value
        val id = state.selected?.id ?: return@command
        if (state.sending || expected != state.uncertain?.string("clientId")) return@command
        val submission = state.uncertain?.let(CodexSubmission::restore) ?: return@command
        val key = OutgoingKey(state.profile.identity, id)
        resolveSubmission(key, address(id), submission, delivered = false)
        removeOutgoing(key, submission.clientId)
    }

    /** The stop ACK is not completion. Only a terminal event or a verified
     * latest-turn read for this exact turn permits a new start. */
    private suspend fun awaitStoppedDraft(target: SessionInfo): SessionInfo {
        val before = mutable.value
        val owner = attachmentScope()
        val buffer = workspace.thread(target.id)
        fun unchanged(s: UiState) = owner == attachmentScope() && s.foreground && s.connected &&
            s.selected?.id == target.id && s.draftRevision == before.draftRevision &&
            s.draft == before.draft && s.attachments == before.attachments && s.queue.isEmpty() &&
            s.queueError == null && !s.attachmentsBusy
        mutable.update { it.copy(replacing = true, error = null) }
        try {
            val completed = withTimeoutOrNull(10_000L) {
                val reader = sessionClient()
                check(reader.queue(reader.session(target.id)).isEmpty() && unchanged(mutable.value) &&
                    mutable.value.selected?.activeTurnId == target.activeTurnId) {
                    "任务、队列或草稿已变化，未停止"
                }
                check(stopTurn(target)) { "当前任务已变化，草稿未发送" }
                state.first {
                    val live = it.selected?.activeTurnId.orEmpty()
                    !unchanged(it) || !it.stopping || (live.isNotBlank() && live != target.activeTurnId)
                }
            }
            check(completed != null && unchanged(mutable.value) && unchanged(completed) &&
                !completed.stopping && completed.selected?.runtime == "idle" &&
                !buffer.running && buffer.turnId == target.activeTurnId) {
                "未确认原任务已停止，或草稿已变化。请核对后手动发送"
            }
            return checkNotNull(completed.selected)
        } finally {
            if (owner == attachmentScope()) mutable.update { it.copy(replacing = false) }
        }
    }

    fun interrupt(expected: SessionInfo? = mutable.value.selected) = command {
        if (expected != null && !mutable.value.replacing) stopTurn(expected)
    }

    private suspend fun stopTurn(expected: SessionInfo): Boolean {
        val session = mutable.value.selected ?: return false
        val id = session.id
        val turn = session.activeTurnId
        if (expected.id != id || expected.activeTurnId != turn || !mutable.value.connected) return false
        val adapter = sessionClient()
        val buffer = workspace.thread(id)
        if (!buffer.beginStop(turn)) return false
        mutable.update { it.copy(stopping = true) }
        try {
            adapter.interrupt(adapter.session(id), turn, UUID.randomUUID().toString())
            if (workspace.known(id) === buffer && buffer.acknowledgeStop(turn)) checkStopped(id, turn, buffer)
            return true
        } catch (e: Exception) {
            buffer.stopFailed(turn)
            if (mutable.value.selected?.id == id && workspace.known(id) === buffer)
                mutable.update { it.copy(stopping = buffer.stopping != null) }
            throw e
        }
    }

    /** Poll only for the acknowledged turn. Never automatically repeat a stop. */
    private fun checkStopped(id: String, turn: String, buffer: CodexConversation) {
        val connection = rpc ?: return
        val adapter = sessionClient(connection)
        fun current() = rpc === connection && workspace.known(id) === buffer && buffer.stopping == turn &&
            mutable.value.selected?.id == id && mutable.value.foreground
        viewModelScope.launch {
            for (wait in listOf(1000L, 2000L, 4000L)) {
                delay(wait)
                if (!current()) return@launch
                val last = try { adapter.latestTurn(adapter.session(id), timeout = 4000) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                if (!current()) return@launch
                if (last != null && (last.id != turn || last.status != "inProgress")) {
                    if (last.id == turn) sync.acceptTurn(id, turn, last.status)
                    recoverCurrent(requestFreshRead = true)
                    return@launch
                }
            }
            if (current()) recoverCurrent(requestFreshRead = true)
        }
    }

    fun toggleFollowUp() {
        val prefer = !mutable.value.preferQueue
        mutable.update { it.copy(preferQueue = prefer) }
        viewModelScope.launch {
            runCatching { withContext(prefsDisk) { vault.put("follow-up", if (prefer) "queue" else "steer") } }
                .onFailure { e ->
                    mutable.update { if (it.preferQueue == prefer) it.copy(preferQueue = !prefer) else it }
                    fail(e)
                }
        }
    }

    fun changeQueue(entry: QueuedMessage, previous: List<QueuedMessage>, text: String? = null, direction: Int = 0, saved: () -> Unit = {}) = action {
        val initial = mutable.value
        val id = initial.selected?.id ?: return@action
        val scope = attachmentScope()
        val reader = sessionClient()
        fun valid() = scope == attachmentScope() && mutable.value.let {
            it.connected && !it.sending && !it.historyCached && it.queueError == null && it.queue == previous
        }
        check(valid()) { "请先刷新待发消息" }
        try {
            try {
                reader.changeQueue(reader.session(id), previous, entry, text, direction, ::valid)
            } catch (e: java.io.IOException) {
                // A lost reply is not a rejection. Verify without replaying the edit.
                if (text == null || scope != attachmentScope()) throw e
            }
            val actual = reader.queue(reader.session(id))
            if (scope != attachmentScope()) return@action
            if (text == null) check(actual.map { it.id } == com.gmch.codexremote.engines.codex.movedQueueIds(previous, entry, direction)) { "队列顺序已变化，请再试一次" }
            else {
                val row = actual.firstOrNull { it.id == entry.id } ?: error("这条消息已不在队列中，请看聊天记录")
                check((row.photos?.caption ?: row.text) == text.ifBlank { "" }) { "待发消息有变化，请刷新后再试。" }
            }
            saved()
        } finally { if (scope == attachmentScope()) sync.refreshQueue(id) }
    }

    fun hostQueueAction(item: QueuedMessage, session: SessionInfo) = action {
        val current = mutable.value
        if (!current.useHost || !current.connected || current.historyCached || current.sending ||
            current.selected?.id != session.id || item.hostRevision <= 0 || item !in current.queue) return@action
        val method = when (item.hostState) {
            "paused" -> "queue.resume"
            "unknown" -> "queue.dismiss"
            "waiting" -> {
                check(canInsertQueued(current, item, session.activeTurnId)) { "任务或消息已变化，请重新选择。" }
                validateCodexIntent(MessageDelivery.Steer, checkNotNull(current.selected),
                    session.activeTurnId, current.stopping, current.historyCached)
                "queue.promote"
            }
            else -> return@action
        }
        val scope = attachmentScope()
        try {
            client().call(method, obj("threadId" to session.id, "queuedSubmissionId" to item.id,
                "hostRevision" to item.hostRevision, "expectedTurnId" to session.activeTurnId))
            if (method == "queue.dismiss" && scope == attachmentScope()) {
                workspace.thread(session.id).removeQueued(item.id)
                mutable.update { it.copy(queue = it.queue.filterNot { row -> row.id == item.id }) }
                dismissQueueHandoff(item)
            }
        } finally {
            if (scope == attachmentScope() && mutable.value.connected) {
                sync.refreshQueue(session.id)
                recoverCurrent(requestFreshRead = true)
            }
        }
    }

    fun dismissQueueHandoff(message: QueuedMessage) {
        mutable.update { it.copy(handoffs = it.handoffs.filterNot { row -> row.clientId == message.clientId }) }
    }

    fun deleteQueued(message: QueuedMessage) = command {
        val state = mutable.value
        val id = state.selected?.id ?: return@command
        if (state.sending || state.historyCached || state.queueError != null || message !in state.queue) return@command
        val connection = client()
        val selection = selectionVersion
        val adapter = sessionClient(connection)
        val ref = adapter.session(id)
        val token = id to message.id
        if (!removingQueued.add(token)) return@command
        try {
            val fresh = adapter.queue(ref).firstOrNull { it.id == message.id }
            if (rpc !== connection || selection != selectionVersion || mutable.value.selected?.id != id) return@command
            check(fresh == message && message in mutable.value.queue) { "队列已变化，请重新确认" }
            if (adapter.removeQueued(ref, message.id, message.hostRevision) && rpc === connection) {
                val buffer = workspace.thread(id)
                buffer.removeQueued(message.id)
                dismissQueueHandoff(message)
                if (mutable.value.selected?.id == id) mutable.update { it.copy(queue = buffer.queue) }
            }
        } finally {
            removingQueued.remove(token)
            if (rpc === connection) sync.refreshQueue(id)
        }
    }

    private fun readPins(profile: ConnectionProfile): Set<String> =
        runCatching { JSONArray(vault.get("pins:${profile.identity}") ?: "[]").strings().toSet() }.getOrDefault(emptySet())

    private fun refreshBlocked() {
        if (!queueSummary || !mutable.value.connected) return
        val connection = rpc ?: return
        summaryJob?.cancel()
        summaryJob = viewModelScope.launch {
            delay(150)
            try {
                val ids = connection.call("host/blockedQueues", obj()).optJSONArray("threads").strings().toSet()
                ensureActive()
                if (connection === rpc) mutable.update { it.copy(blockedQueues = ids) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the last confirmed summary until the next refresh. */ }
        }
    }

    internal fun openAlert(target: TaskAlerts.Target) {
        val s = mutable.value
        if (!s.saved || s.profile.identity != target.profile) {
            mutable.update { it.copy(error = "提醒来自其他开发机，请先切换连接。") }
            return
        }
        openThread(s.sessions.find { it.id == target.thread }
            ?: SessionInfo(target.thread, "任务提醒", "", "", "notLoaded", 0))
        if (!s.connected) connect()
    }

    fun openPending(id: String) {
        val s = mutable.value
        if (id !in s.pendingThreadIds()) return
        openThread(s.sessions.find { it.id == id } ?: SessionInfo(id, "待处理会话", "", "", "notLoaded", 0))
    }

    fun togglePin(id: String) {
        val state = mutable.value
        if (state.selected?.id != id) return
        val previous = state.pins
        val pins = if (id in previous) previous - id else previous + id
        val identity = state.profile.identity
        mutable.update { it.copy(pins = pins) }
        viewModelScope.launch {
            runCatching { withContext(prefsDisk) { vault.put("pins:$identity", JSONArray(pins.toList()).toString()) } }
                .onFailure { e ->
                    mutable.update { if (it.profile.identity == identity && it.pins == pins) it.copy(pins = previous) else it }
                    fail(e)
                }
        }
    }

    fun changeReadState(item: SessionInfo) = command {
        val current = mutable.value.selected ?: return@command
        check(current.id == item.id && current.readRevision == item.readRevision) { "已读状态已变化，请重新确认" }
        val connection = client()
        val read = sessionClient(connection).markRead(item, item.unread)
        if (rpc === connection) mutable.update {
            it.applyDirectoryEvent("thread/readState/changed", obj("threadId" to item.id, "readState" to read))
        }
    }

    fun loadArchives(more: Boolean) = action {
        val connection = client()
        val cursor = if (more) mutable.value.archiveCursor else null
        try {
            val (rows, next) = sessionClient(connection).archives(cursor)
            if (rpc === connection) mutable.update {
                it.copy(archives = ((if (more) it.archives else emptyList()) + rows).distinctBy(SessionInfo::id),
                    archiveCursor = next, archiveError = null)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (rpc === connection) mutable.update { it.copy(archiveError = e.message ?: "读取归档失败") } }
    }

    fun archive(id: String) = action {
        val connection = client()
        val reader = sessionClient(connection)
        fun checkReady() {
            val s = mutable.value
            val target = s.selected
            check(connection === rpc && target?.id == id && !target.archived && target.runtime != "active" &&
                !s.editorLoading && !s.historyLoading && !s.sending && s.uncertain == null && s.queue.isEmpty() &&
                s.queueError == null && s.editorError == null && !s.attachmentsBusy &&
                s.approvals.none { it.threadId == id } && s.prompts.none { it.threadId == id }) {
                "还有消息在等待处理，请先查看。"
            }
        }
        checkReady()
        val ref = reader.session(id)
        check(reader.latestTurn(ref)?.status != "inProgress") { "任务正在执行" }
        if (mutable.value.selected?.runtime != "notLoaded") check(reader.queue(ref).isEmpty()) { "有待发送消息" }
        checkReady()
        reader.setArchived(id, true)
        if (connection === rpc) {
            mutable.update { it.applyDirectoryEvent("thread/archived", obj("threadId" to id)) }
            if (mutable.value.selected?.id == id) back()
        }
    }

    fun unarchive(id: String) = action {
        val connection = client()
        sessionClient(connection).setArchived(id, false)
        if (connection === rpc) {
            mutable.update { it.applyDirectoryEvent("thread/unarchived", obj("threadId" to id)) }
            recoverCurrent(requestFreshRead = true)
        }
    }

    fun rename(name: String) = action {
        val id = mutable.value.selected?.id ?: return@action
        require(name.isNotBlank())
        val adapter = sessionClient()
        adapter.rename(adapter.session(id), name)
        if (mutable.value.selected?.id == id) {
            recoverCurrent(requestFreshRead = true)
        }
    }
    /** Answer a pending approval on the connection it arrived on. */
    fun decide(approval: PendingApproval, decision: String, reviewed: TimelineItem? = null) = command {
        val generation = epoch
        if (approval.generation != generation) return@command
        val current = mutable.value.approvals.firstOrNull { it == approval }
            ?: return@command // Resolved elsewhere or the connection changed: card is already gone.
        check(!current.sent) { "该审批已应答，等待服务器确认" }
        check(current.threadId == mutable.value.selected?.id) { "会话已切换，请重新确认" }
        check(current.canDecide(decision, mutable.value, reviewed)) { "请确认决策可用且已读取完整改动" }
        val connection = client()
        val token = generation to current.key
        if (!answering.add(token)) return@command
        try { connection.respond(current.rawId, obj("decision" to decision)) }
        finally { answering.remove(token) }
        // A write succeeding only means the answer left this device. Flip to sent only while
        // the same generation still owns the card — a resolved notification processed during
        // the write must not resurrect it.
        mutable.update { state ->
            if (generation == epoch && state.approvals.any { it == current })
                state.copy(approvals = state.approvals.map { if (it == current) it.copy(sent = true) else it })
            else state
        }
    }

    fun answerPrompt(prompt: CodexPrompt, values: Map<String, String>, decline: Boolean = false) = command {
        val s = mutable.value
        if (!s.connected || prompt.generation != epoch || s.selected?.id != prompt.threadId ||
            s.prompts.none { it === prompt } || prompt.sent) return@command
        val result = prompt.response(values, decline)
        val token = epoch to prompt.key
        if (!answering.add(token)) return@command
        try {
            client().respond(prompt.rawId, result)
            mutable.update { state ->
                state.copy(prompts = state.prompts.map { if (it === prompt) it.copy(sent = true) else it })
            }
        } finally { answering.remove(token) }
    }

    private fun handle(message: JSONObject) {
        val method = message.string("method")
        val p = message.optJSONObject("params") ?: obj()
        val threadId = p.string("threadId")
        val selected = mutable.value.selected
        if (selected != null && threadId == selected.id && (method.startsWith("item/") || method.startsWith("turn/"))) {
            lastLiveEventAt = System.currentTimeMillis()
            lastLiveEventThreadId = threadId
        }
        if (method == "thread/queue/changed") refreshBlocked()
        if (method == "host/changed" && mutable.value.useHost) {
            if (selected?.id == threadId && mutable.value.foreground) {
                val liveStreaming = selected.runtime == "active" &&
                    lastLiveEventThreadId == threadId &&
                    System.currentTimeMillis() - lastLiveEventAt < 8_000L
                if (!liveStreaming) recoverCurrent(requestFreshRead = true)
            }
            return
        }
        if (!mutable.value.foreground && (method == "turn/completed" || message.has("id") && threadId.isNotBlank()))
            runCatching { TaskAlerts.post(getApplication(), method != "turn/completed", mutable.value.profile.identity, threadId) }
        if (message.has("id")) {
            // Server-initiated request. Approvals we can render enter the pending list;
            // anything else is left unconsumed so another client stays free to answer it.
            val approval = PendingApproval.parse(message, epoch)
            if (approval != null) {
                mutable.update { state ->
                    state.copy(approvals = state.approvals.filterNot { it.key == approval.key } + approval)
                }
            } else {
                val prompt = CodexPrompt.parse(message, epoch)
                if (prompt != null) mutable.update { state ->
                    if (state.prompts.any { it.threadId == threadId && it.key == prompt.key }) state
                    else state.copy(prompts = state.prompts + prompt)
                } else mutable.update { it.copy(error = "这条请求需要在电脑上处理") }
            }
            return
        }
        if (method == "serverRequest/resolved") {
            // Another client answered (or the server cancelled): withdraw the card by its
            // type-sensitive request id. Never matches a differently-typed id.
            val resolvedKey = PendingApproval.keyOf(p.opt("requestId"))
            mutable.update { state -> state.copy(
                approvals = state.approvals.filterNot { it.key == resolvedKey && it.threadId == threadId },
                prompts = state.prompts.filterNot { it.key == resolvedKey && it.threadId == threadId }) }
        }
        if (method == "thread/tokenUsage/updated" && threadId.isNotBlank()) {
            val usage = p.optJSONObject("tokenUsage")?.let(ContextUsage::parse)
            if (usage != null) mutable.update { it.copy(contextUsage = it.contextUsage + (threadId to usage)) }
        }
        if (method == "thread/settings/updated") p.optJSONObject("threadSettings")?.let { acceptSettings(threadId, ModelSettings.parse(it)) }
        if (method == "account/rateLimits/updated") refreshQuota(fromEvent = true)
        if (method == "account/updated") {
            accountVersion++; modelsJob?.cancel(); quotaJob?.cancel(); modelsJob = null; quotaJob = null; quotaRefreshPending = false
            mutable.update { it.copy(models = emptyList(), quota = null, modelsError = null, quotaError = null, modelsLoading = false, quotaLoading = false) }
            refreshModels(); refreshQuota()
        }
        when (method) {
            "thread/started", "thread/archived", "thread/unarchived", "thread/name/updated",
            "thread/readState/changed", "thread/closed" -> {
                mutable.update { it.applyDirectoryEvent(method, p) }
                if (method == "thread/closed") workspace.known(threadId)?.disconnected()
                if (method == "thread/unarchived" && mutable.value.selected == null && mutable.value.foreground) recoverCurrent()
            }
        }
        sync.event(method, threadId, p)
    }
    override fun onCleared() {
        draftTimer?.cancel()
        dirtyDrafts.keys.toList().forEach { persistDraft(it) }
        photoCache.cancelPending()
        media?.close()
        rpc?.close()
        transport?.close()
        super.onCleared()
    }
}
