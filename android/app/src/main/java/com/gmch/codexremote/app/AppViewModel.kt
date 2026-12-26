package com.gmch.codexremote.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gmch.codexremote.*
import com.gmch.codexremote.engines.verifyCodexEnvironment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class AppViewModel(app: Application) : AndroidViewModel(app) {
    val taskTarget = MutableStateFlow<TaskAlerts.Target?>(null)
    val store = EnvironmentStore.forApp(app)
    private var remote: RemoteViewModel? = null
    private var secretsExpiry: Job? = null
    private var started = false
    val environment = EnvironmentController(app, viewModelScope, store,
        ::verifyCodexEnvironment,
        beforeChange = { remote?.environmentChanging() },
        changed = { reconnect -> reload(reconnect) })

    private fun reload(reconnect: Boolean) {
        val vm = remote ?: return
        if (vm.reloadEnvironment() && started && reconnect && vm.state.value.saved) vm.connect()
    }

    fun bind(vm: RemoteViewModel) {
        if (remote === vm) return
        remote?.background()
        remote = vm
        if (started) vm.foreground()
    }

    fun start() {
        if (started) return
        secretsExpiry?.cancel()
        val previous = environment.state.value.environment.revision
        if (!environment.refresh() || environment.state.value.environment.revision != previous) {
            remote?.environmentChanging()
            reload(false)
        }
        started = true
        remote?.foreground()
    }

    fun stop() {
        if (!started) return
        started = false
        remote?.background()
        secretsExpiry = viewModelScope.launch { delay(BACKGROUND_GRACE_MS); store.clearPassphrases() }
    }

    fun trustHost(expected: HostChallenge, revision: Long) {
        val vm = remote ?: return
        if (environment.state.value.busy || vm.state.value.challenge != expected || expected.changed ||
            revision != vm.environmentRevision || revision != store.refresh().revision) return
        environment.trust(expected)
    }
    override fun onCleared() {
        store.clearPassphrases()
        super.onCleared()
    }
}
