package com.gmch.codexremote

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gmch.codexremote.engines.codex.*
import kotlinx.coroutines.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexTools(vm: RemoteViewModel, s: UiState, session: SessionInfo, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<AccessMode?>(null) }
    var section by remember { mutableStateOf("") }
    var path by remember { mutableStateOf(session.cwd) }
    var skills by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var goal by remember { mutableStateOf<ThreadGoal?>(null) }
    var objective by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf("") }
    var voiceOwner by remember { mutableStateOf("") }
    val available = !busy && s.connected && !s.busy && !s.sending && !session.archived
    fun run(block: suspend ThreadOperations.() -> Unit) {
        if (!available) return
        busy = true
        error = null
        scope.launch {
            try { vm.operations(session).block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "没能完成操作，请检查电脑是否在线。" }
            finally { busy = false }
        }
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && !text.isNullOrBlank() && voiceOwner == vm.attachmentScope()) {
            vm.appendDraft(text)
            close()
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!busy) close() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(section.ifEmpty { "会话工具" }, style = MaterialTheme.typography.titleLarge)
            if (section.isNotEmpty()) TextButton({ section = ""; error = null }, enabled = !busy) { Text("返回工具") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            when (section) {
                "目标" -> {
                    goal?.let { g ->
                        Text("${g.status} · 已使用 ${g.tokens} tokens")
                        Row {
                            if (g.status != "complete") TextButton({ run {
                                goal = setGoal(null, if (g.status == "active") "paused" else "active", null)
                            } }, enabled = available) { Text(if (g.status == "active") "暂停" else "恢复执行") }
                            TextButton({ section = "清除目标" }, enabled = available) { Text("清除目标") }
                        }
                    }
                    OutlinedTextField(objective, { objective = it }, label = { Text("目标内容") })
                    OutlinedTextField(budget, { budget = it.filter(Char::isDigit) }, label = { Text("Token 预算，留空不限") })
                    Text("保存或恢复目标可能启动后续执行并消耗额度。")
                    Button({ run { goal = setGoal(objective.trim(), "active", budget.toLongOrNull()) } },
                        enabled = available && objective.isNotBlank() && (budget.isBlank() || (budget.toLongOrNull() ?: 0L) > 0)) { Text("保存并启动") }
                }
                "清除目标" -> {
                    Text("确认清除当前目标？已有消息保留。")
                    Button({ run { clearGoal(); goal = null; section = "" } }, enabled = available) { Text("确认清除") }
                }
                "分叉" -> {
                    Text("从当前会话建立独立分支，原草稿保留。可以选择项目根目录内已有的 Git 工作树。")
                    OutlinedTextField(path, { path = it }, label = { Text("工作目录") })
                    Button({ run { val created = fork(path.trim(), s.profile.root); vm.showFork(created); close() } },
                        enabled = available && path.startsWith("/") && session.runtime != "active") { Text("创建并打开分支") }
                }
                "技能" -> {
                    if (skills.isEmpty() && !busy) Text("没有可用技能")
                    skills.forEach { (name, description) ->
                        TextButton({ vm.appendDraft("$" + name + " "); close() }) { Text("$name · $description") }
                    }
                }
                "执行权限" -> {
                    Text("只修改当前会话。完全访问允许开发机免审批执行，请确认目录和权限。")
                    AccessMode.entries.forEach { option ->
                        OutlinedButton({ confirm = option }, enabled = available && session.runtime != "active") {
                            Text(option.label)
                        }
                    }
                }
                else -> {
                    val settings = s.modelSettings
                    val current = AccessMode.entries.find { it.type == settings?.sandbox }
                    Text("当前权限 · ${if (settings?.fullAccess == true) AccessMode.Full.label else if (current == AccessMode.Full) "完全访问 · 需审批" else current?.label ?: "待核对"}")
                    OutlinedButton({ section = "执行权限" }, enabled = available) { Text("切换权限") }
                    OutlinedButton({ run {
                        val expected = checkNotNull(settings)
                        vm.confirmMode(session, mode(null, !expected.planMode, expected)); close()
                    } }, enabled = available && settings?.confirmed == true && session.runtime != "active") {
                        Text(if (settings?.planMode == true) "退出计划模式" else "开启计划模式")
                    }
                    OutlinedButton({ run {
                        goal = readGoal()
                        objective = goal?.objective.orEmpty()
                        budget = goal?.budget?.toString().orEmpty()
                        section = "目标"
                    } }, enabled = available) { Text("管理目标") }
                    OutlinedButton({ section = "分叉" }, enabled = available) { Text("分叉到新会话") }
                    OutlinedButton({ run { skills = skills(); section = "技能" } }, enabled = available) { Text("添加技能到草稿") }
                    OutlinedButton({
                        voiceOwner = vm.attachmentScope()
                        try {
                            speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
                        } catch (_: android.content.ActivityNotFoundException) { error = "系统未安装语音识别服务" }
                    }, enabled = !busy && !s.editorLoading) { Text("系统语音输入到草稿") }
                    Text("语音由设备选择的识别服务处理，不会自动发送。")
                }
            }
        }
    }
    confirm?.let { access ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("改为${access.label}？") },
            text = { Text("会话 ${session.title}\n目录 ${session.cwd}\n将影响后续任务。") },
            confirmButton = { TextButton({
                confirm = null
                run { vm.confirmMode(session, mode(access, null, s.modelSettings ?: ModelSettings(session.model, null, "default"))); close() }
            }, enabled = available && session.runtime != "active") { Text("确认切换") } },
            dismissButton = { TextButton({ confirm = null }) { Text("取消") } })
    }
}
