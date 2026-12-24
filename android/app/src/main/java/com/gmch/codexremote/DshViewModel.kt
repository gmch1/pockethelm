package com.gmch.codexremote

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gmch.codexremote.app.EnvironmentStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DshState(
    val webOrigin: String? = null,
    val challenge: HostChallenge? = null,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
)

/** DSH owns the sessions and queue. Android owns only the paired web tunnel. */
class DshViewModel(app: Application) : AndroidViewModel(app) {
    private val environmentStore = EnvironmentStore.forApp(app)
    private val vault = environmentStore.vault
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
    private var proxy: DshWebProxy? = null
    private var job: Job? = null
    private var backgroundJob: Job? = null
    private var generation = 0
    private var profile: ConnectionProfile? = null
    private var manuallyDisconnected = false
    init {
        runCatching { environmentStore.refresh() }.getOrNull()?.let {
            profile = it.profile.takeIf { _ -> it.saved }
            appliedEnvironmentRevision = it.revision
        }
    }

    fun enter() { active = true; foreground() }
    fun leave() { active = false }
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
        if (changed) disconnect()
        return true
    }

    fun foreground() {
        keepConnection()
        if (transport?.isWebSessionAlive() == false && mutable.value.connected) {
            disconnect("网页通道已断开，正在重连…")
        }
        if (active && reloadEnvironment() && !mutable.value.connected && !manuallyDisconnected) connect()
    }

    fun background() {
        if (!visible) return
        visible = false
        backgroundJob?.cancel()
        backgroundJob = viewModelScope.launch { delay(BACKGROUND_GRACE_MS); disconnect() }
    }
    fun disconnectManually() { manuallyDisconnected = true; disconnect() }

    private fun disconnect(error: String? = null) {
        generation++
        job?.cancel()
        job = null
        proxy?.close()
        proxy = null
        val old = transport
        transport = null
        old?.close()
        if (old != null && retiringTransport == null) retiringTransport = old
        mutable.value = DshState(error = error)
    }

    fun connect() {
        if (!reloadEnvironment()) return
        manuallyDisconnected = false
        if (job?.isActive == true || state.value.connected) return
        job = viewModelScope.launch {
            val epoch = ++generation
            mutable.value = DshState(busy = true)
            val ssh = SshTransport()
            transport = ssh
            try {
                val next = profile ?: error("请先在连接页扫码配对开发机")
                require(next.useDeviceKey) { "DeepSeek 需要扫码配对的设备连接" }
                retiringTransport?.let {
                    check(it.awaitRetired()) { "旧连接尚未释放，请稍后重连" }
                    retiringTransport = null
                }
                ssh.connect(next, vault, "", "", com.gmch.codexremote.engines.BuiltinEndpoints.DshWeb)
                currentCoroutineContext().ensureActive()
                prepareWebCookies(vault, next.resumeIdentity)
                val key = "dsh:webPort:${next.resumeIdentity}"
                val saved = withContext(Dispatchers.IO) { vault.get(key)?.toIntOrNull() ?: 0 }
                var opening: DshWebProxy? = null
                val onBroken: () -> Unit = {
                    viewModelScope.launch {
                        if (epoch == generation && mutable.value.connected) {
                            disconnect("网页通道已断开，请重新连接")
                        }
                    }
                }
                try {
                    val tunnel = withContext(Dispatchers.IO) {
                        try {
                            DshWebProxy(saved) { ssh.forwardDshWeb(next, it, onBroken) }
                        } catch (e: java.net.BindException) {
                            if (saved == 0) throw e
                            DshWebProxy(0) { ssh.forwardDshWeb(next, it, onBroken) }
                        }.also { opening = it }
                    }
                    if (generation != epoch) return@launch
                    val boundPort = tunnel.origin.substringAfterLast(':')
                    withContext(Dispatchers.IO) { vault.put(key, boundPort) }
                    proxy = tunnel
                    opening = null
                    mutable.value = DshState(connected = true, webOrigin = tunnel.origin)
                } finally {
                    opening?.close()
                }
            } catch (e: HostIdentityException) {
                if (epoch == generation) mutable.value = DshState(challenge = e.challenge)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch == generation) mutable.value = DshState(error = connectionFailureMessage(e, "跳板机"))
            } finally {
                if (epoch != generation || !state.value.connected) {
                    ssh.close()
                    if (epoch == generation) {
                        transport = null
                        if (retiringTransport == null) retiringTransport = ssh
                    }
                }
            }
        }
    }

    fun dismissError() { mutable.update { it.copy(error = null) } }
    override fun onCleared() { disconnect(); super.onCleared() }
}
