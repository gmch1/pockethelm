package com.gmch.codexremote

import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import com.gmch.codexremote.app.AppViewModel
import com.gmch.codexremote.app.CodexApp
import kotlinx.coroutines.cancel

@Composable
internal fun RemoteApp(vm: RemoteViewModel) {
    val app = remember(vm) { AppViewModel(vm.getApplication()).apply { bind(vm) } }
    DisposableEffect(app) {
        app.start()
        onDispose { app.stop(); app.viewModelScope.cancel() }
    }
    CodexApp(app, vm)
}
