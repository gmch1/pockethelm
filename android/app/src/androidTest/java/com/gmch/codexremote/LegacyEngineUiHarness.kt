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
internal fun EngineApp(codex: RemoteViewModel, zcode: ZcodeViewModel) {
    val app = remember(codex) { AppViewModel(codex.getApplication()) }
    val dsh = remember(codex) { DshViewModel(codex.getApplication()) }
    val registry = remember(codex, zcode) { builtinEngines(app.viewModelScope, codex, zcode, dsh) }
    val legacy by codex.state.collectAsState()
    // Bind once per app/registry pair; remember must return a value (lint RememberReturnType).
    remember(app, registry) {
        app.bind(registry.runtime, legacyEnvironmentVerifier)
        app.selectEngine(codex.state.value.engine)
        true
    }
    LaunchedEffect(legacy.engine) { app.selectEngine(legacy.engine) }
    DisposableEffect(app) {
        app.start()
        onDispose { app.stop(); app.viewModelScope.cancel(); dsh.viewModelScope.cancel() }
    }
    RegisteredEngineApp(app, registry)
}

@Composable
internal fun RemoteApp(vm: RemoteViewModel) {
    val app = remember(vm) { AppViewModel(vm.getApplication()) }
    val zcode = remember(vm) { ZcodeViewModel(vm.getApplication()) }
    val dsh = remember(vm) { DshViewModel(vm.getApplication()) }
    val registry = remember(vm) { builtinEngines(app.viewModelScope, vm, zcode, dsh) }
    remember(app) { app.bind(registry.runtime, legacyEnvironmentVerifier); true }
    DisposableEffect(app) {
        app.start()
        onDispose { app.stop(); app.viewModelScope.cancel(); zcode.viewModelScope.cancel(); dsh.viewModelScope.cancel() }
    }
    CompositionLocalProvider(LocalEngineDescriptors provides registry.runtime.descriptors) { RemoteApp(vm, app) }
}
