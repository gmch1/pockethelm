package com.gmch.codexremote

import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import com.gmch.codexremote.app.AppViewModel
import com.gmch.codexremote.app.LocalEngineDescriptors
import com.gmch.codexremote.app.EngineApp as RegisteredEngineApp
import com.gmch.codexremote.engines.*
import kotlinx.coroutines.cancel

/** Keep existing isolated UI fixtures, but route them through the production app
 * coordinator/registry. This overload exists only in androidTest, never in the APK. */
@Composable
internal fun EngineApp(codex: RemoteViewModel, dsh: DshViewModel) {
    val app = remember(codex) { AppViewModel(codex.getApplication()) }
    val registry = remember(codex, dsh) { builtinEngines(app.viewModelScope, codex, dsh) }
    // Bind once per app/registry pair; remember must return a value (lint RememberReturnType).
    remember(app, registry) {
        app.bind(registry.runtime, legacyEnvironmentVerifier)
        true
    }
    DisposableEffect(app) {
        app.start()
        onDispose { app.stop(); app.viewModelScope.cancel() }
    }
    RegisteredEngineApp(app, registry)
}

@Composable
internal fun RemoteApp(vm: RemoteViewModel) {
    val app = remember(vm) { AppViewModel(vm.getApplication()) }
    val dsh = remember(vm) { DshViewModel(vm.getApplication()) }
    val registry = remember(vm) { builtinEngines(app.viewModelScope, vm, dsh) }
    remember(app) { app.bind(registry.runtime, legacyEnvironmentVerifier); true }
    DisposableEffect(app) {
        app.start()
        onDispose { app.stop(); app.viewModelScope.cancel(); dsh.viewModelScope.cancel() }
    }
    CompositionLocalProvider(LocalEngineDescriptors provides registry.runtime.descriptors) { RemoteApp(vm, app) }
}
