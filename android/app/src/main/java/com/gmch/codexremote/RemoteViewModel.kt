package com.gmch.codexremote

import android.app.Application
import com.gmch.codexremote.application.OutgoingLedger
import android.net.Uri
import com.gmch.codexremote.app.EnvironmentStore
import com.gmch.codexremote.app.EnvironmentController
import com.gmch.codexremote.engines.verifyLegacyEnvironment
import com.gmch.codexremote.engines.codex.CodexEngineClient
import com.gmch.codexremote.engines.codex.CodexAttachment
import com.gmch.codexremote.engines.contract.*
import com.gmch.codexremote.engines.contract.EngineOrigin
import com.gmch.codexremote.engines.contract.SessionQuery
import com.gmch.codexremote.engines.contract.HistoryCursor
import com.gmch.codexremote.engines.presentationItem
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
    val recoveryPhase: RecoveryPhase = RecoveryPhase.Cached,
    val connected: Boolean = false, val busy: Boolean = false, val foreground: Boolean = false,
    val sessionsCached: Boolean = false, val historyCached: Boolean = false,
    val status: String = "尚未连接", val error: String? = null, val challenge: HostChallenge? = null,
    val tab: Int = 0, val sessions: List<SessionInfo> = emptyList(), val cursor: String? = null,
    val selected: SessionInfo? = null, val items: List<TimelineItem> = emptyList(), val historyCursor: String? = null,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val queue: List<QueuedMessage> = emptyList(), val projects: List<String> = emptyList(),
    val draft: String = "", val uncertain: JSONObject? = null, val diff: String = "", val lastSync: Long = 0,
    val targetKeyName: String = "未导入", val jumpKeyName: String = "未导入", val version: String = "",
    val models: List<ModelOption> = emptyList(), val modelsLoading: Boolean = false, val modelsError: String? = null,
    val historyLoading: Boolean = false, val historyError: String? = null, val sending: Boolean = false,
    val modelSettings: ModelSettings? = null, val settingsNotice: String? = null,
    val quota: AccountQuota? = null, val quotaLoading: Boolean = false, val quotaError: String? = null,
    val approvals: List<PendingApproval> = emptyList(),
    val attachments: List<ChatAttachment> = emptyList(), val attachmentsBusy: Boolean = false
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
    private val timeline = LinkedHashMap<String, TimelineItem>()
    private val imageProcessor by lazy { ImageProcessor(app) }
    private val attachmentSerial = java.util.concurrent.atomic.AtomicLong(0)
    // attachmentId -> dev-machine path written this scope. A retried batch reuses its path.
    private val writtenFiles = LinkedHashMap<String, String>()
    // Ids whose message may already reference the file (dispatch started, outcome known or
    // unknown): never fs/remove'd. Once a send settles, entries leave writtenFiles instead.
    private val protectedIds = HashSet<String>()
    private val statusRevisions = mutableMapOf<String, Long>()
    private val turnRevisions = mutableMapOf<String, Long>()
    // Locally-sent messages awaiting reconciliation, keyed by environment identity + session
    // so a profile switch or a conversation switch never leaks records across.
    private val outgoingLedger = OutgoingLedger(::publishOutgoing)
    private val outgoingBySession = outgoingLedger.records
    private var paintJob: Job? = null
    private val cache = ResumeCache(app, "codex")
    private val restoreJob: Job
    private var backgroundJob: Job? = null
    private var statusJob: Job? = null
    private var listVersion = 0
    internal val recovery = SessionRecovery(viewModelScope)
    private var manuallyDisconnected = false
    private val pausedAux = mutableSetOf<String>()
    private var backgroundAt = 0L
    private var listSyncedAt = 0L
    private var projectsSyncedAt = 0L

    init {
        runCatching {
            val environment = environmentStore.refresh()
            appliedEnvironmentRevision = environment.revision
            mutable.update { it.copy(profile = environment.profile, saved = environment.saved,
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
                timeline.clear(); restored.items.forEach { timeline[it.id] = it }
                mutable.update { it.copy(items = restored.items, tab = restored.tab, historyCached = true, historyError = null) }
            }
        }
        viewModelScope.launch {
            restoreJob.join()
            state.map { if (it.saved) ResumeSnapshot.codex(it) else null }.distinctUntilChanged().conflate().collect { snapshot ->
                if (snapshot != null) try { cache.write(snapshot) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                delay(500) // Bound disk writes while still checkpointing a continuous response stream.
            }
        }
    }

    private fun fail(t: Throwable) { mutable.update { it.copy(error = t.message ?: t.javaClass.simpleName) } }
    fun dismissError() { mutable.update { it.copy(error = null) } }
    fun tab(index: Int) { mutable.update { it.copy(tab = index) } }
    private fun localKey(type: String, id: String) = "$type:${mutable.value.profile.identity}:$id"
    private fun client() = rpc ?: error("请先连接开发机")
    internal fun sessionClient(connection: RpcClient = client()) = CodexEngineClient(
        EngineOrigin(mutable.value.profile.resumeIdentity, "codex", mutable.value.profile.binary), connection, mutable.value.profile.root)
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
        val interruptedAux = pausedAux.toSet(); pausedAux.clear()
        if ("aux:refreshModels" in interruptedAux) refreshModels()
        if ("aux:refreshQuota" in interruptedAux) refreshQuota()
        if ("aux:session-status" in interruptedAux) refreshSessionStatuses()
        // The age shortcut is valid only after a completed read. A canceled first
        // read/refresh must restart even when the background visit lasted one frame.
        if (mutable.value.recoveryPhase == RecoveryPhase.Ready &&
            System.currentTimeMillis() - backgroundAt < 5_000) {
            mutable.value.selected?.id?.let(::recoverReceipts)
            return
        }
        recoverCurrent()
    }

    /** One current detail target; list refreshes cannot swallow a selected-session read. */
    private fun recoverCurrent(): Job? {
        if (!mutable.value.connected) return null
        val session = mutable.value.selected
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            session?.id ?: "list", selectionVersion)
        fun current() = epoch == target.generation && selectionVersion == target.selection &&
            mutable.value.profile.resumeIdentity == target.environment && mutable.value.selected?.id == session?.id
        return recovery.launch(if (session == null) "list" else "detail", target, ::current,
            started = { mutable.update { it.copy(recoveryPhase = RecoveryPhase.Restoring,
                historyLoading = session != null, historyError = null, error = null) } },
            failed = { e -> mutable.update { it.copy(recoveryPhase = RecoveryPhase.Failed,
                historyLoading = false, historyError = if (session != null) e.message else it.historyError,
                error = e.message) } },
            finished = { mutable.update { it.copy(historyLoading = false,
                recoveryPhase = if (it.recoveryPhase == RecoveryPhase.Failed) it.recoveryPhase else RecoveryPhase.Ready) } }) {
            if (session != null) loadThreadGuarded(session.id)
            else {
                loadSessions(false)
                if (mutable.value.projects.isEmpty() || System.currentTimeMillis() - projectsSyncedAt > 60_000) loadProjects()
            }
        }
    }

    private fun pauseRecovery(all: Boolean = false) {
        recovery.cancel("receipt")
        if (all) {
            pausedAux += recovery.activeLanes().filter { it == "aux:refreshModels" || it == "aux:refreshQuota" || it == "aux:session-status" }
            recovery.cancelAll()
        } else { recovery.cancel("detail"); recovery.cancel("list") }
        // Keep a successfully loaded target fresh across short pauses; navigation
        // always invalidates it, and interrupted/failed reads remain eligible to retry.
        mutable.update { it.copy(historyLoading = false,
            recoveryPhase = if (all && it.recoveryPhase == RecoveryPhase.Ready) RecoveryPhase.Ready else RecoveryPhase.Cached) }
    }
    fun disconnectManually() { manuallyDisconnected = true; disconnect() }
    fun keepConnection() { backgroundJob?.cancel(); backgroundJob = null }
    fun leave() {
        mutable.update { it.copy(foreground = false) }
        backgroundAt = System.currentTimeMillis()
        refreshJob?.cancel()
        pauseRecovery(all = true)
    }
    fun background() {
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
            disconnect("后台连接已释放 · 返回后自动连接")
        }
    }
    fun disconnect(reason: String = "已断开 · 执行保留在开发机") {
        epoch++
        attachmentSerial.incrementAndGet()
        backgroundJob?.cancel(); backgroundJob = null; statusJob?.cancel()
        connectionJob?.cancel(); connectionJob = null; refreshJob?.cancel()
        pauseRecovery(all = true)
        pausedAux.clear() // A new connection starts fresh global reads itself.
        modelsJob?.cancel(); quotaJob?.cancel(); quotaRefreshPending = false
        rpc?.close(); rpc = null
        val old = transport; transport = null
        if (old != null && retiringTransport == null) retiringTransport = old
        viewModelScope.launch(Dispatchers.IO) { old?.close() }
        // A request still in flight loses its channel: the outcome is unknown, never a failure.
        outgoingBySession.keys.toList().forEach { markOutgoingUncertain(it) }
        mutable.update {
            it.copy(connected = false, busy = false, sending = false, historyLoading = false, recoveryPhase = RecoveryPhase.Cached,
                selected = it.selected?.copy(runtime = "notLoaded", activeTurnId = "", lastTurnStatus = ""),
                // A session opened but never loaded must not fall back to the new-thread empty state.
                historyError = if (it.selected != null && it.items.isEmpty() && it.historyLoading)
                    "连接已断开，未能加载会话内容，重连后重试" else it.historyError,
                status = reason, challenge = null,
                modelsLoading = false, quotaLoading = false, modelSettings = it.modelSettings?.copy(confirmed = false),
                // Local cards die with the connection; the server keeps the request for
                // other clients and a stale answer must never reach a new connection.
                approvals = emptyList(),
                // Attachment drafts are memory-scoped: a reconnect does not restore them,
                // and the file registry dies with the connection scope.
                attachments = emptyList(), attachmentsBusy = false)
        }
        writtenFiles.clear()
    }

    internal fun environmentChanging() { cancelEnvironmentActions(); manuallyDisconnected = false; disconnect() }
    internal fun reloadEnvironment(): Boolean {
        return runCatching {
            val next = environmentStore.refresh()
            if (next.revision == appliedEnvironmentRevision) return true
            val profileChanged = next.profile != mutable.value.profile
            cancelEnvironmentActions()
            disconnect()
            appliedEnvironmentRevision = next.revision
            if (profileChanged) {
                selectionVersion++; timeline.clear(); outgoingBySession.clear()
                mutable.update { it.copy(sessions = emptyList(), selected = null, items = emptyList(), queue = emptyList(),
                    projects = emptyList(), cursor = null, draft = "", uncertain = null, diff = "",
                    sessionsCached = false, historyCached = false, models = emptyList(), modelsError = null,
                    modelSettings = null, settingsNotice = null, quota = null, quotaError = null) }
            }
            mutable.update { it.copy(profile = next.profile, saved = next.saved,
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

    fun connect() {
        if (!reloadEnvironment()) return
        manuallyDisconnected = false
        if (connectionJob?.isActive == true) return
        if (mutable.value.connected) { refresh(); return }
        connectionJob = viewModelScope.launch {
            restoreJob.join()
            run {
                val generation = ++epoch
                val ssh = SshTransport()
                transport = ssh
                mutable.update { it.copy(busy = true, error = null, status = "正在连接 SSH…", challenge = null) }
                try {
                    retiringTransport?.let { check(it.awaitClosed()) { "旧连接尚未释放，请稍后重连" }; retiringTransport = null }
                    val connectionDeadline = System.nanoTime() + 45_000_000_000L
                    withContext(RecoveryDeadline(connectionDeadline)) { ssh.connect(mutable.value.profile, vault, environmentStore.targetPassphrase, environmentStore.jumpPassphrase, com.gmch.codexremote.engines.BuiltinEndpoints.Codex) }
                    ensureActive()
                    val connection = RpcClient(ssh.input, ssh.output, { event ->
                        withContext(Dispatchers.Main) { if (generation == epoch) handle(event) }
                    }, { error -> viewModelScope.launch {
                        if (generation == epoch) {
                            disconnect("连接中断 · 点击刷新重连")
                            mutable.update { it.copy(error = "${error.message}\n${ssh.diagnostics}".trim()) }
                        }
                    } })
                    rpc = connection
                    val initialized = withContext(RecoveryDeadline(connectionDeadline)) { connection.initialize() }
                    ensureActive()
                    mutable.update { it.copy(connected = true, status = "已连接", version = initialized.string("userAgent")) }
                    refreshModels(); refreshQuota()
                    recoverCurrent()
                    scheduleRefresh()
                } catch (e: HostIdentityException) {
                    if (generation == epoch) mutable.update { it.copy(challenge = e.challenge, connected = false, status = "核对 SSH 主机指纹") }
                } catch (e: CancellationException) { throw e }
                catch (t: Throwable) {
                    val label = if (mutable.value.profile.useJump) "跳板机" else "开发机"
                    if (generation == epoch) mutable.update { it.copy(connected = false, status = "连接失败", error = connectionFailureMessage(t, label)) }
                }
                finally {
                    if (!mutable.value.connected || generation != epoch) {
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
        recoverCurrent()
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

    private suspend fun resumeSettings(id: String, connection: RpcClient = client(), yoloMode: Boolean = false): CodexAttachment {
        val generation = epoch; val selection = selectionVersion
        val adapter = sessionClient(connection)
        return adapter.attach(adapter.session(id), yoloMode) { settings ->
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
                withTimeout(5000) { state.first { generation != epoch || selection != selectionVersion || (settingsRevisions[id] ?: 0) > revision } }
                if (generation == epoch && selection == selectionVersion) mutable.update { it.copy(settingsNotice = "已更新会话设置，后续轮次及排队任务生效") }
            } catch (e: RpcException) { throw e }
            catch (e: Exception) {
                if (generation == epoch && selection == selectionVersion) mutable.update {
                    it.copy(modelSettings = it.modelSettings?.copy(confirmed = false), settingsNotice = "设置结果待核对，请刷新；不会自动重试", error = "设置结果待核对，请刷新确认")
                }
                throw e
            }
        }
    }
    private fun scheduleRefresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (isActive) {
                delay(20_000)
                if (mutable.value.connected && mutable.value.foreground && !mutable.value.busy) {
                    if (mutable.value.selected == null) recoverCurrent()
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
        val page = reader.sessions(SessionQuery(if (more) reader.cursor(mutable.value.cursor) else null, 30))
        if (generation != epoch || request != listVersion) return
        val previous = mutable.value.sessions.associateBy { it.id }
        val base = page.items.map { it.native }.map { session ->
            val old = previous[session.id]
            if (old != null && old.updatedAt == session.updatedAt && old.runtime == session.runtime)
                session.copy(lastTurnStatus = old.lastTurnStatus, activeTurnId = old.activeTurnId) else session
        }
        listSyncedAt = System.currentTimeMillis()
        // Publish the first RPC immediately. Slow per-session status queries never block navigation.
        mutable.update { state -> state.copy(sessions = (if (more) state.sessions + base else base).distinctBy { it.id },
            sessionsCached = false, cursor = page.next?.token, lastSync = listSyncedAt) }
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
                    val revision = turnRevisions[session.id] ?: 0L
                    try {
                        val reader = sessionClient(connection)
                        val last = reader.latestTurn(reader.session(session.id), timeout = 10_000)
                        if (generation == epoch && request == listVersion && revision == (turnRevisions[session.id] ?: 0L))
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
    fun moreSessions() = action { if (mutable.value.cursor != null) loadSessions(true) }

    private suspend fun loadProjects() {
        val generation = epoch
        val projects = sessionClient().projects()
        if (generation != epoch) return
        projectsSyncedAt = System.currentTimeMillis()
        mutable.update { it.copy(projects = projects.projects.map { p -> p.path }) }
    }

    fun openThread(session: SessionInfo) {
        pauseRecovery()
        selectionVersion++
        timeline.clear()
        discardAttachmentDraft("切换会话")
        val outKey = OutgoingKey(mutable.value.profile.identity, session.id)
        // Re-entering a thread with a request still in flight must show 发送中 again —
        // otherwise the settled-protection banner would appear for an unsettled send.
        val inFlight = outgoingBySession[outKey]?.any { it.state == OutgoingState.SENDING } == true
        // Offline there is no request in flight, so never fake a loading spinner.
        mutable.update { it.copy(selected = session, tab = 0, historyCached = false, items = emptyList(), historyCursor = null, queue = emptyList(), diff = "", modelSettings = null, settingsNotice = null,
            historyLoading = mutable.value.connected && !inFlight,
            historyError = if (mutable.value.connected) null else "离线缓存 · 重连后加载会话内容",
            sending = inFlight,
            draft = vault.get(localKey("draft", session.id)).orEmpty(),
            uncertain = vault.get(localKey("pending", session.id))?.let(::JSONObject),
            outgoing = (outgoingBySession[outKey] ?: emptyList()).toList()) }
        // A persisted pending receipt restores its 待确认 bubble after a restart/return —
        // but never over an existing record: an in-flight SENDING, or a settled
        // ACCEPTED/FAILED receipt, must not be downgraded by replaying the old receipt.
        mutable.value.uncertain?.let { receipt ->
            val clientId = receipt.string("clientId")
            if (clientId.isNotBlank()) {
                val key = OutgoingKey(mutable.value.profile.identity, session.id)
                // Restore only when no record with this id exists (fresh map after restart);
                // an in-flight SENDING or a settled receipt must never be downgraded.
                if (outgoingBySession[key]?.any { it.clientId == clientId } != true)
                    addOutgoing(key, OutgoingMessage(session.id, clientId,
                        receipt.string("text"), OutgoingState.UNCERTAIN, createdAt = messageTimestamp(receipt.opt("submittedAtMs"))))
            }
        }
        if (mutable.value.connected) recoverCurrent()
    }
    fun retryHistory() { recoverCurrent() }
    // Only the first history of an empty session reports inline loading; refreshing an
    // already-loaded session keeps its messages visible instead of flashing a spinner.
    private suspend fun loadThreadGuarded(id: String) {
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
    fun back() { pauseRecovery(); selectionVersion++; discardAttachmentDraft("返回列表"); mutable.update { it.copy(selected = null, items = emptyList(), queue = emptyList(), draft = "", uncertain = null, diff = "", historyLoading = false, historyError = null, sending = false, outgoing = emptyList(), attachments = emptyList(), attachmentsBusy = false) }; timeline.clear() }

    private suspend fun loadThread(id: String) {
        val version = selectionVersion
        val generation = epoch
        val baseline = timeline.toMap()
        val statusRevision = statusRevisions[id] ?: 0L
        val turnRevision = turnRevisions[id] ?: 0L
        val connection = client()
        val metadata = connection.call("thread/read", obj("threadId" to id, "includeTurns" to false)).getJSONObject("thread")
        val session = SessionInfo.parse(metadata)
        // Subscribe to a thread already owned by this daemon. Merely viewing a disk-only thread never starts another engine.
        val attachment = if (session.runtime != "notLoaded") resumeSettings(id, connection) else null
        if (attachment?.unmaterialized == true) {
            if (generation != epoch || version != selectionVersion || mutable.value.selected?.id != id) return
            val live = mutable.value.selected!!
            val empty = SessionInfo.parse(attachment.response.getJSONObject("thread"))
            val updated = if ((statusRevisions[id] ?: 0L) == statusRevision) empty else empty.copy(
                runtime = live.runtime, lastTurnStatus = live.lastTurnStatus, activeTurnId = live.activeTurnId)
            mutable.update { it.copy(selected = updated, items = timeline.values.toList(), historyCursor = null,
                historyLoading = false, historyError = null, historyCached = false,
                modelSettings = it.modelSettings ?: ModelSettings.metadata(metadata), lastSync = System.currentTimeMillis()) }
            reconcilePending(id); reconcileOutgoing(id)
            return
        }
        if (session.runtime == "notLoaded" && generation == epoch && version == selectionVersion && mutable.value.selected?.id == id)
            mutable.update { it.copy(modelSettings = ModelSettings.metadata(metadata)) }
        val reader = sessionClient(connection)
        val ref = reader.session(id)
        val latest = reader.latestTurn(ref)
        reader.history(ref, onPage = { snapshot ->
            withContext(Dispatchers.Main) {
                if (generation == epoch && mutable.value.selected?.id == id && version == selectionVersion) {
                    applyHistorySnapshot(timeline, snapshot.items.map { it.presentationItem() }, baseline)
                    mutable.update { it.copy(items = timeline.values.toList(), historyCursor = snapshot.next?.token) }
                }
            }
        })
        if (generation != epoch || mutable.value.selected?.id != id || version != selectionVersion) return
        var updated = session.copy(model = mutable.value.modelSettings?.model ?: session.model, lastTurnStatus = latest?.status.orEmpty(),
            activeTurnId = if (session.runtime == "active" && latest?.status == "inProgress") latest.id else "")
        if ((statusRevisions[id] ?: 0L) != statusRevision) {
            // A completion/next-turn event may arrive while history is being paged in.
            mutable.value.selected?.let { liveStatus ->
                updated = updated.copy(runtime = liveStatus.runtime)
                if ((turnRevisions[id] ?: 0L) != turnRevision) updated = updated.copy(
                    lastTurnStatus = liveStatus.lastTurnStatus, activeTurnId = liveStatus.activeTurnId)
                else if (liveStatus.runtime != "active") updated = updated.copy(activeTurnId = "")
            }
        }
        mutable.update { it.copy(selected = updated, items = timeline.values.toList(),
            historyLoading = false, historyError = null, historyCached = false,
            sessions = it.sessions.map { old -> if (old.id == id) updated else old }, lastSync = System.currentTimeMillis()) }
        if (session.runtime != "notLoaded") loadQueue(id)
        reconcilePending(id)
        reconcileOutgoing(id)
        recoverReceiptsForTurn(id, latest?.id.orEmpty())
    }

    fun moreHistory() = action {
        val id = mutable.value.selected?.id ?: return@action
        val cursor = mutable.value.historyCursor ?: return@action
        val scope = RequestScope(epoch, selectionVersion, id)
        mutable.update { it.copy(historyLoading = true) }
        try {
            val reader = sessionClient()
            val ref = reader.session(id)
            val result = reader.history(ref, HistoryCursor(ref, cursor))
            // A late success from a superseded selection must not splice into the new session.
            if (!scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id)) return@action
            val old = timeline.toMap(); timeline.clear()
            result.items.map { it.presentationItem() }.forEach { timeline[it.id] = it }
            old.forEach { (id, item) -> timeline[id] = item.copy(timestampMs = item.timestampMs.takeIf { it > 0 } ?: timeline[id]?.timestampMs ?: 0) }
            mutable.update { it.copy(items = timeline.values.toList(), historyCursor = result.next?.token) }
            reconcilePending(id)
            reconcileOutgoing(id)
        } finally {
            // Never clear the loading state of a session opened while this page was in flight.
            if (scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id))
                mutable.update { it.copy(historyLoading = false) }
        }
    }

    private suspend fun loadQueue(id: String) {
        val result = client().call("thread/queue/list", obj("threadId" to id, "limit" to 100))
        if (mutable.value.selected?.id == id) mutable.update { it.copy(queue = result.optJSONArray("data").objects().map(QueuedMessage::parse)) }
        reconcileOutgoing(id)
    }

    fun createThread(cwd: String, name: String) = action {
        val created = sessionClient().create(EngineCreateRequest(UUID.randomUUID().toString(), cwd, name))
        val session = created.session.native
        pauseRecovery(); selectionVersion++; timeline.clear()
        mutable.update { it.copy(recoveryPhase = RecoveryPhase.Ready, selected = session, items = emptyList(), queue = emptyList(),
            historyCursor = null, draft = "", uncertain = null, diff = "", tab = 0, modelSettings = created.settings, settingsNotice = null,
            historyLoading = false, historyError = null, historyCached = false, sending = false, outgoing = emptyList()) }
        loadSessions(false)
    }
    private fun assertYolo(result: JSONObject) {
        check(result.string("approvalPolicy") == "never" && result.optJSONObject("sandbox")?.string("type") == "dangerFullAccess") {
            "服务器未启用 YOLO，未发送任务。请检查服务器策略。"
        }
    }

    fun draft(text: String) {
        val id = mutable.value.selected?.id ?: return
        mutable.update { it.copy(draft = text) }
        runCatching { vault.put(localKey("draft", id), text) }.onFailure(::fail)
    }

    /** Picks one image, decodes/normalizes it off the main thread, appends to the batch.
     *  The pick is bound to its scope: a late result after a session switch, reconnect or
     *  another pick is dropped, never appended into whatever is on screen now. */
    fun attachmentScope(): String = "${epoch}:${selectionVersion}:${mutable.value.selected?.id}"

    fun addAttachment(uri: Uri, displayName: String, mime: String?, scope: String = attachmentScope()) {
        if (scope != attachmentScope()) return
        if (mutable.value.attachmentsBusy) return
        check(mutable.value.attachments.size < ImagePolicy.MESSAGE_MAX) { "一条消息最多 ${ImagePolicy.MESSAGE_MAX} 张图片" }
        val generation = epoch
        val selection = selectionVersion
        val sessionId = mutable.value.selected?.id ?: return
        val serial = attachmentSerial.incrementAndGet()
        mutable.update { it.copy(attachmentsBusy = true, error = null) }
        viewModelScope.launch {
            val processed = withContext(Dispatchers.IO) { imageProcessor.process(uri, displayName, mime) }
            // Only this pick may clear its own busy flag (the entry gate rejects parallel
            // picks), but appending additionally requires the original scope.
            if (attachmentSerial.get() != serial) return@launch
            mutable.update { state ->
                if (epoch != generation || selectionVersion != selection || state.selected?.id != sessionId)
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

    /** Removes a draft attachment. Files of dispatched (or dispatched-but-unsettled)
     *  batches may already be referenced by the server and are never deleted; unsent
     *  written files are removed exactly. */
    fun removeAttachment(id: String) = action {
        mutable.value.attachments.firstOrNull { it.id == id } ?: return@action
        mutable.update { it.copy(attachments = it.attachments.filterNot { a -> a.id == id }, error = null) }
        if (id in protectedIds) return@action
        val path = writtenFiles.remove(id)
        if (path != null && mutable.value.connected) {
            val cleanupKey = "attachment-cleanup:${mutable.value.profile.identity}"
            recordAttachmentCleanup(cleanupKey, path, true)
            try { client().call("fs/remove", obj("path" to path)); recordAttachmentCleanup(cleanupKey, path, false) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Cleanup is best-effort; the file sits in /tmp. */ }
        }
    }

    // Only exact, definitely-unsent paths enter this metadata-only cleanup journal.
    private fun recordAttachmentCleanup(key: String, path: String, add: Boolean) {
        val paths = runCatching { JSONArray(vault.get(key) ?: "[]") }.getOrDefault(JSONArray())
        val values = (0 until paths.length()).map { paths.getString(it) }.toMutableSet()
        if (add) values.add(path) else values.remove(path)
        vault.put(key, JSONArray(values.toList()).toString())
    }

    /** Drops the in-memory attachment batch on scope switches; unsent written files are
     *  removed exactly, dispatched/protected ones keep their files for the server. */
    private fun discardAttachmentDraft(@Suppress("UNUSED_PARAMETER") reason: String) {
        attachmentSerial.incrementAndGet()
        val doomed = writtenFiles.filterKeys { it !in protectedIds }
        writtenFiles.keys.removeAll { it !in protectedIds }
        mutable.update { it.copy(attachments = emptyList(), attachmentsBusy = false) }
        if (doomed.isEmpty() || !mutable.value.connected) return
        val connection = client()
        val cleanupKey = "attachment-cleanup:${mutable.value.profile.identity}"
        viewModelScope.launch {
            try {
                doomed.values.forEach { recordAttachmentCleanup(cleanupKey, it, true) }
                doomed.values.forEach { path ->
                    connection.call("fs/remove", obj("path" to path))
                    recordAttachmentCleanup(cleanupKey, path, false)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Best-effort cleanup of unsent files. */ }

        }
    }

    /** UI entry (2026-11-15): the 排队/插入 toggle is gone and callers send(false);
     * the steer parameter stays as the contract/test channel only. */
    fun send() = send(false)

    fun send(steer: Boolean) = action {
        val selected = mutable.value.selected ?: return@action
        val selection = selectionVersion
        val generation = epoch
        val env = mutable.value.profile.identity
        val key = OutgoingKey(env, selected.id)
        val pendingKey = localKey("pending", selected.id)
        val draftKey = localKey("draft", selected.id)
        val text = mutable.value.draft.trim()
        val attachments = mutable.value.attachments
        require(text.isNotBlank() || attachments.isNotEmpty()) { "请先输入消息或添加图片" }
        check(!steer || attachments.isEmpty()) { "带图片的消息暂不支持介入执行" }
        check(!mutable.value.attachmentsBusy) { "图片处理中，请稍候再发送" }
        check(mutable.value.uncertain == null) { "先核对上一条消息的发送状态" }
        // A previous send may still be in flight after a switch away and back; its persisted
        // receipt must not be overwritten by a second dispatch.
        check(mutable.value.outgoing.none { it.state == OutgoingState.SENDING }) { "上一条消息仍在发送中，请稍候" }
        val clientId = UUID.randomUUID().toString()
        val submittedAt = System.currentTimeMillis()
        val receipt = obj("clientId" to clientId, "text" to text, "submittedAtMs" to submittedAt)
        // The bubble appears before any RPC: resumeSettings, the dispatch, and the first
        // streamed output all happen after the user already sees the message with 发送中.
        addOutgoing(key, OutgoingMessage(selected.id, clientId,
            listOf(text, attachments.joinToString(" ") { "[图片]" }).filter { it.isNotBlank() }.joinToString(" "),
            OutgoingState.SENDING, createdAt = submittedAt, precedingItemIds = mutable.value.items.takeLast(32).map { it.id }))
        mutable.update { it.copy(sending = true, attachmentsBusy = attachments.isNotEmpty()) }
        var dispatched = false
        var ackAccepted = false
        try {
            val attachment = resumeSettings(selected.id, yoloMode = true)
            val result = attachment.response
            if (!attachment.unmaterialized) assertYolo(result)
            check(generation == epoch && selection == selectionVersion) { "会话已切换，消息尚未发送" }
            val resumed = SessionInfo.parse(result.getJSONObject("thread"))
            // The first turn carries explicit YOLO overrides below. A thread already
            // starting elsewhere must settle before we choose queue/steer semantics.
            if (attachment.unmaterialized) check(resumed.runtime == "idle") { "会话正在初始化，请稍后刷新再发送；草稿已保留" }
            if (steer) check(resumed.runtime == "active" && selected.activeTurnId.isNotBlank()) { "当前没有可介入的执行，请刷新后重试" }
            // Images upload to fixed dev-machine paths first; a failed write keeps the whole
            // batch for retry, and a retried batch reuses its already-written paths.
            // Captured connection + scope: every suspension re-checks before touching
            // shared registries, so a switch/reconnect mid-upload can never carry the old
            // batch (or its writes) into the new connection.
            val connection = client()
            val imagePaths = attachments.map { item ->
                check(generation == epoch && selection == selectionVersion) { "会话已切换，图片未发送" }
                writtenFiles[item.id] ?: ImagePolicy.codexPath(item.id).also { path ->
                    connection.call("fs/writeFile", obj("path" to path,
                        "dataBase64" to java.util.Base64.getEncoder().encodeToString(item.data)))
                    check(generation == epoch && selection == selectionVersion) { "会话已切换，图片未发送" }
                    writtenFiles[item.id] = path
                }
            }
            if (imagePaths.isNotEmpty()) receipt.put("imagePaths", JSONArray(imagePaths))
            val sender = sessionClient(connection)
            val ref = sender.session(selected.id)
            val sent = sender.sendAttached(EngineMessage(ref, clientId, text,
                if (steer) MessageDelivery.Steer else MessageDelivery.Auto, selected.activeTurnId,
                attachments = attachments.zip(imagePaths).map { (item, path) ->
                    EngineAttachment(ref, path, item.fileName, item.mime, item.bytes.toLong())
                }), attachment) {
                check(generation == epoch && selection == selectionVersion) { "会话已切换，消息尚未发送" }
                vault.put(pendingKey, receipt.toString())
                mutable.update { it.copy(uncertain = receipt) }
                protectedIds.addAll(attachments.map { it.id })
                dispatched = true
            }
            ackAccepted = true
            // The receipt states what the server did with the submission, not that the model
            // has read it; the bubble stays until history or the queue reconciles it by id.
            val (settled, ack) = when (sent.delivery) {
                ReceiptDelivery.Steered -> OutgoingState.ACCEPTED to "已插入"
                ReceiptDelivery.Queued -> OutgoingState.QUEUED to "已排队"
                ReceiptDelivery.Accepted -> OutgoingState.ACCEPTED to "已接收"
            }
            updateOutgoing(key, clientId) { it.copy(state = settled, receipt = ack) }
            vault.put(pendingKey, null)
            val clearDraft = vault.get(draftKey)?.trim() == text
            if (clearDraft) vault.put(draftKey, "")
            // Dispatched batches keep their dev-machine files (history restores by path);
            // they leave the removable-registry so later cleanup can never touch them.
            writtenFiles.keys.removeAll { it in protectedIds }
            if (generation == epoch && mutable.value.selected?.id == selected.id)
                mutable.update { it.copy(draft = if (clearDraft) "" else it.draft, uncertain = null,
                    attachments = it.attachments.filterNot { a -> a.id in attachments.map { b -> b.id } },
                    attachmentsBusy = if (selection == selectionVersion) false else it.attachmentsBusy) }
        } catch (e: EngineRejectedException) {
            vault.put(pendingKey, null)
            updateOutgoing(key, clientId) { it.copy(state = OutgoingState.FAILED) }
            if (generation == epoch && mutable.value.selected?.id == selected.id) mutable.update { it.copy(uncertain = null) }
            throw e
        } catch (e: RpcException) {
            // An explicit server rejection is authoritative: 发送失败, draft kept. Before the
            // write this also means nothing was sent; afterwards the server answered for the write.
            vault.put(pendingKey, null)
            updateOutgoing(key, clientId) { it.copy(state = OutgoingState.FAILED) }
            if (generation == epoch && mutable.value.selected?.id == selected.id) mutable.update { it.copy(uncertain = null) }
            throw e
        } catch (e: CancellationException) {
            // RpcClient.call surfaces timeouts as cancellation: a dispatched write may still
            // land → 结果待确认 with pending kept. Before dispatch, nothing was sent → 发送失败.
            if (dispatched) markOutgoingUncertain(key, clientId)
            else updateOutgoing(key, clientId) { it.copy(state = OutgoingState.FAILED) }
            throw e
        } catch (e: Exception) {
            if (dispatched) {
                // The channel settled without a definitive answer: 结果待确认; the persisted
                // pending receipt drives the same protection. Never auto-replayed.
                markOutgoingUncertain(key, clientId)
            } else {
                vault.put(pendingKey, null)
                updateOutgoing(key, clientId) { it.copy(state = OutgoingState.FAILED) }
                if (generation == epoch && mutable.value.selected?.id == selected.id) mutable.update { it.copy(uncertain = null) }
            }
            throw e
        } finally {
            // Clear the in-flight marker for exactly this environment+session on the current
            // connection. Re-entering the same session (selectionVersion moved on) must still
            // see the settled state; a different session's flag is untouched.
            if (epoch == generation && mutable.value.profile.identity == env &&
                mutable.value.selected?.id == selected.id)
                mutable.update { it.copy(sending = false, attachmentsBusy = if (selection == selectionVersion) false else it.attachmentsBusy) }
        }
        // Refresh boundary: after the ack was accepted, a failing history read must never
        // turn the already-accepted message into 发送失败/待确认 — it surfaces as historyError.
        if (ackAccepted && generation == epoch && mutable.value.selected?.id == selected.id)
            loadThreadGuarded(selected.id)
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

    /** Drops bubbles whose real userMessage (or queue entry) has arrived under the same id. */
    private fun reconcileOutgoing(id: String) {
        if (mutable.value.selected?.id != id) return
        val key = OutgoingKey(mutable.value.profile.identity, id)
        val list = outgoingBySession[key] ?: return
        if (list.isEmpty()) return
        val itemIds = timeline.values.filter { it.kind == "userMessage" }
            .map { it.clientId }.filter { it.isNotBlank() }.toSet()
        val queueIds = mutable.value.queue.map { it.clientId }.filter { it.isNotBlank() }.toSet()
        val formalIds = timeline.values.filter { it.kind == "userMessage" }.map { it.id }.toSet()
        list.filter { it.confirmedItem?.id in formalIds }.map { it.clientId }.forEach { removeOutgoing(key, it) }
        outgoingLedger.reconcile(key, itemIds, queueIds)
    }

    private fun recoverReceipts(id: String) = recoverReceiptsForTurn(id, mutable.value.selected?.activeTurnId.orEmpty())

    private fun recoverReceiptsForTurn(id: String, turnId: String) {
        if (!mutable.value.connected || !mutable.value.foreground || mutable.value.selected?.id != id) return
        val key = OutgoingKey(mutable.value.profile.identity, id)
        val ids = outgoingBySession[key].orEmpty().filter {
            it.confirmedItem == null && it.state in setOf(OutgoingState.ACCEPTED, OutgoingState.UNCERTAIN, OutgoingState.QUEUED)
        }.map { it.clientId }.filter { it.isNotBlank() }.toSet()
        if (ids.isEmpty()) return
        val connection = client()
        val scope = RequestScope(epoch, selectionVersion, id)
        val target = RecoveryTarget(mutable.value.profile.resumeIdentity, "codex", epoch,
            "receipt:$id:$turnId:${ids.sorted().joinToString()}", selectionVersion)
        recovery.launch("receipt", target,
            { scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) && rpc === connection },
            failed = { /* Keep the honest receipt on read failure; no send/retry side effect. */ }) {
            val reader = sessionClient(connection)
            val found = withTimeoutOrNull(20_000) {
                withContext(RecoveryDeadline(System.nanoTime() + 20_000_000_000L)) {
                    reader.findUserMessages(reader.session(id), ids, turnId)
                }
            } ?: return@launch
            if (!scope.appliesTo(epoch, selectionVersion, mutable.value.selected?.id) || rpc !== connection) return@launch
            // Persist reconciliation before marking the in-memory overlay confirmed;
            // a storage failure must remain eligible for a later retry.
            reconcilePending(id, found.map { it.item.clientId }.toSet())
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
                updateOutgoing(key, item.clientId) { record -> record.copy(state = OutgoingState.ACCEPTED, confirmedItem = item,
                    precedingItemIds = when { next >= 0 -> keys.take(next).takeLast(32)
                        before.isNotEmpty() -> before.takeLast(32)
                        keys.isEmpty() -> emptyList()
                        else -> record.precedingItemIds }) }
            }
            if (found.isNotEmpty()) mutable.update { it.copy(items = timeline.values.toList()) }
            reconcileOutgoing(id)
        }
    }

    private fun reconcilePending(id: String, confirmedIds: Set<String> = emptySet()) {
        if (mutable.value.selected?.id != id) return
        val pending = mutable.value.uncertain ?: return
        val clientId = pending.string("clientId")
        // Only a real userMessage (or the matching queue entry) proves the sent message
        // landed; a tool/assistant row sharing the id must never lift the protection,
        // and equal text alone never counts.
        if (clientId in confirmedIds || timeline.values.any { it.kind == "userMessage" && it.clientId == clientId } ||
            mutable.value.queue.any { it.clientId == clientId }) {
            vault.put(localKey("pending", id), null)
            if (mutable.value.draft.trim() == pending.string("text")) { vault.put(localKey("draft", id), ""); mutable.update { it.copy(draft = "") } }
            mutable.update { it.copy(uncertain = null) }
        }
    }
    fun clearUncertain() {
        val id = mutable.value.selected?.id ?: return
        val clientId = mutable.value.uncertain?.string("clientId")
        vault.put(localKey("pending", id), null)
        mutable.update { it.copy(uncertain = null) }
        clientId?.let { removeOutgoing(OutgoingKey(mutable.value.profile.identity, id), it) }
    }
    fun interrupt() = action {
        val session = mutable.value.selected ?: return@action
        require(session.activeTurnId.isNotBlank()) { "执行轮次尚未同步，请刷新后重试" }
        val adapter = sessionClient()
        adapter.interrupt(adapter.session(session.id), session.activeTurnId, UUID.randomUUID().toString())
    }
    fun deleteQueued(message: QueuedMessage) = action {
        val id = mutable.value.selected?.id ?: return@action
        client().call("thread/queue/delete", obj("threadId" to id, "queuedSubmissionId" to message.id)); loadQueue(id)
    }
    fun rename(name: String) = action {
        val id = mutable.value.selected?.id ?: return@action
        require(name.isNotBlank())
        val adapter = sessionClient()
        adapter.rename(adapter.session(id), name)
        loadThreadGuarded(id); loadSessions(false)
    }
    /** Answer a pending approval on the connection it arrived on. */
    fun decide(approval: PendingApproval, decision: String) = action {
        // Captured under the action mutex: the connection object and the request must both
        // still be the ones the card was rendered from.
        val generation = epoch
        if (approval.generation != generation) return@action
        val current = mutable.value.approvals.firstOrNull { it == approval }
            ?: return@action // Resolved elsewhere or the connection changed: card is already gone.
        check(!current.sent) { "该审批已应答，等待服务器确认" }
        check(current.threadId == mutable.value.selected?.id) { "会话已切换，请重新确认" }
        check(decision in current.decisions) { "该审批不支持此决策" }
        val connection = client()
        connection.respond(current.rawId, obj("decision" to decision))
        // A write succeeding only means the answer left this device. Flip to sent only while
        // the same generation still owns the card — a resolved notification processed during
        // the write must not resurrect it.
        mutable.update { state ->
            if (generation == epoch && state.approvals.any { it == current })
                state.copy(approvals = state.approvals.map { if (it == current) it.copy(sent = true) else it })
            else state
        }
    }

    private fun handle(message: JSONObject) {
        val method = message.string("method")
        val p = message.optJSONObject("params") ?: obj()
        val threadId = p.string("threadId")
        if (message.has("id")) {
            // Server-initiated request. Approvals we can render enter the pending list;
            // anything else is left unconsumed so another client stays free to answer it.
            val approval = PendingApproval.parse(message, epoch)
            if (approval != null) {
                mutable.update { state ->
                    state.copy(approvals = state.approvals.filterNot { it.key == approval.key } + approval)
                }
            } else {
                mutable.update { it.copy(error = "服务器请求交互（$method）。当前客户端不支持该交互类型；请在原终端处理该请求。") }
            }
            return
        }
        if (method == "serverRequest/resolved") {
            // Another client answered (or the server cancelled): withdraw the card by its
            // type-sensitive request id. Never matches a differently-typed id.
            val resolvedKey = PendingApproval.keyOf(p.opt("requestId"))
            mutable.update { it.copy(approvals = it.approvals.filterNot { it.key == resolvedKey && it.threadId == threadId }) }
        }
        if (method == "thread/settings/updated") p.optJSONObject("threadSettings")?.let { acceptSettings(threadId, ModelSettings.parse(it)) }
        if (method == "account/rateLimits/updated") refreshQuota(fromEvent = true)
        if (method == "account/updated") {
            accountVersion++; modelsJob?.cancel(); quotaJob?.cancel(); modelsJob = null; quotaJob = null; quotaRefreshPending = false
            mutable.update { it.copy(models = emptyList(), quota = null, modelsError = null, quotaError = null, modelsLoading = false, quotaLoading = false) }
            refreshModels(); refreshQuota()
        }
        if (method == "thread/status/changed") {
            statusRevisions[threadId] = (statusRevisions[threadId] ?: 0L) + 1L
            val runtime = p.optJSONObject("status")?.string("type") ?: return
            mutable.update { it.copy(sessions = it.sessions.map { s -> if (s.id == threadId) s.copy(runtime = runtime) else s },
                selected = it.selected?.let { s -> if (s.id == threadId) s.copy(runtime = runtime) else s }) }
        }
        if (method == "turn/started" || method == "turn/completed") {
            statusRevisions[threadId] = (statusRevisions[threadId] ?: 0L) + 1L
            turnRevisions[threadId] = (turnRevisions[threadId] ?: 0L) + 1L
            val turn = p.optJSONObject("turn") ?: return
            val status = turn.string("status")
            fun update(s: SessionInfo) = if (s.id != threadId) s else s.copy(runtime = if (status == "inProgress") "active" else "idle",
                lastTurnStatus = status, activeTurnId = if (status == "inProgress") turn.string("id") else "")
            mutable.update { it.copy(sessions = it.sessions.map(::update), selected = it.selected?.let(::update)) }
            if (status != "inProgress") {
                // The turn ended: its approvals can no longer be answered meaningfully.
                val endedTurn = turn.string("id")
                mutable.update { it.copy(approvals = it.approvals.filterNot { it.threadId == threadId && it.turnId == endedTurn }) }
            }
            if (threadId == mutable.value.selected?.id && turn.optJSONObject("error") != null) {
                mutable.update { it.copy(error = turn.optJSONObject("error")?.string("message")) }
            }
        }
        if (threadId != mutable.value.selected?.id) return
        if (method == "turn/completed") recoverReceiptsForTurn(threadId, p.optJSONObject("turn")?.string("id").orEmpty())
        when (method) {
            "item/started", "item/completed" -> p.optJSONObject("item")?.let {
                val parsed = TimelineItem.parse(it)
                val item = parsed.copy(clientId = parsed.clientId.ifBlank { timeline[parsed.id]?.takeIf { old -> old.kind == "userMessage" && parsed.kind == "userMessage" }?.clientId.orEmpty() },
                    timestampMs = messageTimestamp(p.opt("startedAtMs")).takeIf { time -> time > 0 } ?: parsed.timestampMs.takeIf { time -> time > 0 } ?: timeline[parsed.id]?.timestampMs ?: 0)
                val receipt = outgoingBySession[OutgoingKey(mutable.value.profile.identity, threadId)]?.find {
                    it.clientId == item.clientId && it.state != OutgoingState.QUEUED }
                if (item.kind == "userMessage" && item.id !in timeline && receipt?.precedingItemIds != null) {
                    val old = timeline.values.toList()
                    val anchors = receipt.precedingItemIds.toSet()
                    val position = old.indexOfLast { it.id in anchors }
                    timeline.clear()
                    old.take(position + 1).forEach { timeline[it.id] = it }
                    timeline[item.id] = item
                    old.drop(position + 1).forEach { timeline[it.id] = it }
                } else timeline[item.id] = item
                paint()
            }
            "item/agentMessage/delta", "item/commandExecution/outputDelta", "item/plan/delta" -> {
                val id = p.string("itemId")
                val kind = if (method.contains("commandExecution")) "commandExecution" else if (method.contains("plan")) "plan" else "agentMessage"
                val old = timeline[id] ?: TimelineItem(id, kind, "")
                timeline[id] = old.copy(text = (old.text + p.string("delta")).takeLast(120_000)); paint()
            }
            "turn/diff/updated" -> mutable.update { it.copy(diff = p.string("diff")) }
            "thread/queue/changed" -> action { loadQueue(threadId); reconcilePending(threadId); reconcileOutgoing(threadId) }
        }
    }
    private fun paint() {
        if (paintJob?.isActive == true) return
        paintJob = viewModelScope.launch {
            delay(70)
            mutable.update { it.copy(items = timeline.values.toList()) }
            mutable.value.selected?.id?.let { id ->
                // Both reconciliations run only after the new items are published: dropping
                // the local bubble (or the pending protection) earlier would leave a window
                // where neither the bubble nor the formal row shows.
                reconcileOutgoing(id)
                reconcilePending(id)
            }
        }
    }
    override fun onCleared() { rpc?.close(); transport?.close(); super.onCleared() }
}
