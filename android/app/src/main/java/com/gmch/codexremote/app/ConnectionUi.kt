package com.gmch.codexremote.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.content.edit
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gmch.codexremote.HostChallenge
import com.gmch.codexremote.BuildConfig
import com.gmch.codexremote.UiState
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

private val Accent = Color(0xff4b66b4)
private val Muted = Color(0xff58685e)

@Composable
internal fun HostTrustDialog(challenge: HostChallenge?, trust: (HostChallenge) -> Unit, cancel: () -> Unit) {
    challenge?.let { challenge ->
        AlertDialog(onDismissRequest = cancel, title = { Text(if (challenge.changed) "主机身份已改变" else "首次连接主机") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(challenge.host, fontSize = 13.sp)
                Text(challenge.algorithm, color = Muted)
                SelectionContainer { Text(challenge.fingerprint, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                Text(if (challenge.changed) "服务器指纹已变更，为安全起见已停止连接，请先核实主机身份。" else "请核对服务器指纹，确认后下次会自动信任此主机。", fontSize = 13.sp)
            } }, confirmButton = { if (!challenge.changed) TextButton(onClick = { trust(challenge) }) { Text("信任并连接") } },
            dismissButton = { TextButton(onClick = cancel) { Text("取消") } })
    }
}

@Composable
internal fun ConnectionScreen(environment: EnvironmentUiState, connection: UiState, vm: EnvironmentController,
    reconnect: () -> Unit, disconnect: () -> Unit, useHost: Boolean = false, setHost: ((Boolean) -> Unit)? = null) {
    val state = environment.environment
    val busy = environment.busy || connection.busy
    val hosts = remember(state.revision) { runCatching { vm.store.hosts() }.getOrDefault(emptyList()) }
    var switchTo by remember(state.revision) { mutableStateOf<com.gmch.codexremote.ConnectionProfile?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE) }
    var alerts by remember { mutableStateOf(prefs.getBoolean("alerts", false) && com.gmch.codexremote.TaskAlerts.allowed(context)) }
    val requestAlerts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        alerts = ok
        prefs.edit { putBoolean("alerts", ok) }
    }
    switchTo?.let { host ->
        AlertDialog(onDismissRequest = { switchTo = null }, title = { Text("切换开发机？") },
            text = { Text("${host.name} · ${host.root}") },
            confirmButton = { TextButton({ switchTo = null; vm.saveProfile(host, "", "") }, enabled = !busy) { Text("切换") } },
            dismissButton = { TextButton({ switchTo = null }) { Text("取消") } })
    }
    var profile by remember(state.profile) { mutableStateOf(state.profile) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let(vm::pair) }
    val qrImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(vm::pairImage) }
    var targetPass by remember { mutableStateOf("") }
    var jumpPass by remember { mutableStateOf("") }
    val importTarget = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> vm.importKey(uri, false) } }
    val importJump = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> vm.importKey(uri, true) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Outlined.Computer, null, tint = Accent)
                    Column(Modifier.weight(1f)) {
                        Text(if (state.saved) state.profile.name else "连接开发机", style = MaterialTheme.typography.titleLarge)
                        Text(if (environment.busy) environment.status else connection.status, fontSize = 13.sp)
                    }
                    if (state.saved) FilledTonalButton(reconnect, enabled = !busy) {
                        Text(if (connection.connected) "刷新" else "连接")
                    }
                }
                if (state.saved) {
                    Text(listOf(if (state.profile.useJump) "SSH 跳板" else "SSH 直连",
                        if (useHost) "PocketHelm 服务" else "Codex", state.profile.root)
                        .filter { it.isNotBlank() }.joinToString(" · "), fontSize = 12.sp)
                    if (connection.connected) OutlinedButton(disconnect, enabled = !environment.busy) { Text("断开连接") }
                }
            }
        }
        if (setHost != null && state.saved) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("启用开发机后台服务", Modifier.weight(1f))
                Switch(useHost, setHost, enabled = !busy && !connection.connected)
            }
            Text(when {
                connection.connected -> "请先断开连接再切换，已排队消息仍由原服务处理。"
                useHost -> "开启后，手机离线时电脑也会继续发送排队消息。"
                else -> "需先在电脑安装服务；开启后支持离线续发和插队。"
            }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (hosts.any { it.identity != state.profile.identity }) {
            Text("已配对的开发机", style = MaterialTheme.typography.titleMedium)
            hosts.filter { it.identity != state.profile.identity }.forEach { host ->
                OutlinedButton({ switchTo = host }, Modifier.fillMaxWidth(), enabled = !busy) {
                    Text("${host.name} · ${host.root}")
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Codex 本机提醒", Modifier.weight(1f))
            Switch(alerts, { enable ->
                if (enable && android.os.Build.VERSION.SDK_INT >= 33 && !com.gmch.codexremote.TaskAlerts.allowed(context))
                    requestAlerts.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                else { alerts = enable; prefs.edit { putBoolean("alerts", enable) } }
            })
        }
        Text("仅在线时提醒任务完成或待处理事项。普通后台约 30 秒后断开，返回时同步待办。", fontSize = 12.sp)
        Text("扫码连接开发机", style = MaterialTheme.typography.titleLarge)
        Text("扫描电脑上的二维码即可自动完成配对。", color = Muted, fontSize = 13.sp)
        Button({
            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("扫描电脑上的 PocketHelm 连接码").setBeepEnabled(false).setOrientationLocked(false))
        }, Modifier.fillMaxWidth(), enabled = !busy, contentPadding = PaddingValues(15.dp)) {
            Icon(Icons.Outlined.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("扫码连接")
        }
        OutlinedButton({ qrImage.launch("image/*") }, Modifier.fillMaxWidth(), enabled = !busy) { Text("从相册选二维码") }
        Text("二维码 5 分钟内有效，请只扫自己信任的电脑。", color = Muted, fontSize = 11.sp)
        TextButton({ advanced = !advanced }) { Text(if (advanced) "收起手动配置" else "手动配置") }
        if (advanced) {
        Field("环境名称", profile.name) { profile = profile.copy(name = it) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("使用扫码配对密钥", Modifier.weight(1f))
            Switch(profile.useDeviceKey, { profile = profile.copy(useDeviceKey = it) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("使用 SSH 跳板机", Modifier.weight(1f)); Switch(profile.useJump, { profile = profile.copy(useJump = it) })
        }
        if (profile.useJump) {
            Field("跳板主机", profile.jumpHost) { profile = profile.copy(jumpHost = it.trim()) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f)) { Field("跳板端口", profile.jumpPort.toString()) { profile = profile.copy(jumpPort = it.toIntOrNull() ?: 0) } }
                Box(Modifier.weight(1f)) { Field("跳板用户", profile.jumpUser) { profile = profile.copy(jumpUser = it.trim()) } }
            }
            if (!profile.useDeviceKey) {
            OutlinedButton({ importJump.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Key, null); Text("跳板私钥 · ${state.jumpKeyName}") }
            OutlinedTextField(jumpPass, { jumpPass = it }, Modifier.fillMaxWidth(), label = { Text("跳板私钥密码（选填，不保存）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
            }
        }
        HorizontalDivider()
        Field(if (profile.useJump) "开发机地址（跳板内网）" else "开发机地址", profile.host) { profile = profile.copy(host = it.trim()) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) { Field("目标端口", profile.port.toString()) { profile = profile.copy(port = it.toIntOrNull() ?: 0) } }
            Box(Modifier.weight(1f)) { Field("开发机用户", profile.user) { profile = profile.copy(user = it.trim()) } }
        }
        if (!profile.useDeviceKey) {
        OutlinedButton({ importTarget.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Key, null); Text("开发机私钥 · ${state.targetKeyName}") }
        OutlinedTextField(targetPass, { targetPass = it }, Modifier.fillMaxWidth(), label = { Text("开发机私钥密码（选填，不保存）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
        }
        Field("项目根目录", profile.root) { profile = profile.copy(root = it) }
        Field("Codex 命令或绝对路径", profile.binary) { profile = profile.copy(binary = it) }
        Field("自定义 Socket 路径（选填）", profile.socket) { profile = profile.copy(socket = it) }
        Text("留空使用默认服务；私钥仅加密存在手机本地。", fontSize = 11.sp, color = Muted)
        Button({ vm.saveProfile(profile, targetPass, jumpPass); targetPass = ""; jumpPass = "" }, Modifier.fillMaxWidth(), enabled = !busy, contentPadding = PaddingValues(14.dp)) { Text("保存并连接") }
        if (connection.version.isNotBlank()) Text(connection.version, fontSize = 10.sp, color = Muted)
        }
        Text("PocketHelm ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 10.sp)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun Field(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label, fontSize = 12.sp) }, singleLine = true, shape = RoundedCornerShape(10.dp))
}
