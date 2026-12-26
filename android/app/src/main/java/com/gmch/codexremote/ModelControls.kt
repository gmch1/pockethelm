package com.gmch.codexremote

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun percent(value: Double) = String.format(Locale.getDefault(), "%.0f%%", value)
private fun moment(millis: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExecutionControls(state: UiState, vm: RemoteViewModel, pill: Boolean, open: Boolean, consumed: () -> Unit) {
    val id = state.selected?.id ?: return
    var showSettings by remember(id) { mutableStateOf(false) }
    var showQuota by remember(id) { mutableStateOf(false) }
    val settings = state.modelSettings
    val model = state.models.firstOrNull { it.id == settings?.model }
    fun settingsPanel() { showSettings = true; vm.prepareModelSettings(id) }
    val title = model?.name ?: settings?.model?.ifBlank { null } ?: "模型"
    LaunchedEffect(open) { if (open) { consumed(); settingsPanel() } }
    if (pill) Row(Modifier.floatPanel().height(44.dp).widthIn(max = 119.dp).clickable { settingsPanel() }
        .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (settings == null) title else "$title · ${effortLabel(settings.effort)}",
            Modifier.weight(1f, fill = false), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.KeyboardArrowDown, "模型与速度", Modifier.size(16.dp))
    }
    if (showSettings) ModalBottomSheet(onDismissRequest = { showSettings = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("模型与速度", style = MaterialTheme.typography.titleLarge)
            OutlinedButton({ showSettings = false; showQuota = true; vm.refreshQuota() }) {
                Text("上下文与额度" + (state.quota?.remaining?.let { " · 剩余 ${percent(it)}" } ?: ""))
            }
            Text(if (state.selected.runtime == "active") "正在运行的任务不受影响。下一条消息起使用新设置，已排队的消息也会使用。" else "仅对当前会话生效。", fontSize = 12.sp)
            if (!state.connected) Text("当前离线，重连后可修改。", color = MaterialTheme.colorScheme.error)
            state.settingsNotice?.let { Text(it, fontSize = 12.sp) }
            state.modelsError?.let { Text("模型列表更新失败：$it", color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            if (state.modelsLoading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (settings?.confirmed == true && state.models.isNotEmpty()) {
                SettingsEditor(id, settings, state.models, state.connected && !state.busy && !state.modelsLoading) { choice ->
                    vm.updateModelSettings(id, choice); showSettings = false
                }
            } else {
                Text("读取开发机的当前设置后才能修改。", fontSize = 13.sp)
            }
            TextButton({ vm.prepareModelSettings(id, force = true) }, enabled = state.connected && !state.busy && !state.modelsLoading) { Text("刷新模型与设置") }
        }
    }
    if (showQuota) ModalBottomSheet(onDismissRequest = { showQuota = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("会话上下文", style = MaterialTheme.typography.titleLarge)
            val usage = state.contextUsage[id]
            if (usage == null) Text("暂无上下文用量")
            else {
                Text("${usage.used} / ${usage.limit ?: "未知"} tokens")
                usage.percentage?.let { value ->
                    LinearProgressIndicator(progress = { value / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("已用 $value%")
                }
            }
            HorizontalDivider()
            Text("账号剩余额度", style = MaterialTheme.typography.titleLarge)
            Text("该账号在所有设备共用额度。", fontSize = 12.sp)
            if (state.quotaLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!state.connected) Text("离线缓存，重连后刷新。", fontSize = 12.sp)
            state.quotaError?.let { Text("暂时无法读取额度：$it", color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            val quota = state.quota
            if (quota == null) Text(if (state.quotaLoading) "正在读取…" else "暂无额度数据（不代表已用完）", fontSize = 13.sp)
            else {
                Text("更新时间：${moment(quota.updatedAt)}", fontSize = 12.sp)
                if (quota.ordinaryAllowed == false) Text("当前普通额度受限，请以账号页为准。", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                if (quota.buckets.isEmpty()) Text("暂无额度周期信息")
                quota.buckets.forEach { bucket ->
                    HorizontalDivider()
                    Text(bucket.name, style = MaterialTheme.typography.titleMedium)
                    if (bucket.blocked) Text("当前受限", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    if (bucket.windows.isEmpty()) Text("暂无周期额度", fontSize = 13.sp)
                    bucket.windows.forEach { window ->
                        Text("${window.label} · 剩余 ${percent(window.remaining)}", fontSize = 14.sp)
                        LinearProgressIndicator(progress = { (window.remaining / 100).toFloat() }, modifier = Modifier.fillMaxWidth())
                        Text(window.resetsAt?.let {
                            "重置时间：${moment(it * 1000)}" + if (it * 1000 <= System.currentTimeMillis()) "（待刷新）" else ""
                        } ?: "重置时间未提供", fontSize = 11.sp)
                    }
                    if (bucket.unlimitedCredits) Text("点数余额：不限额", fontSize = 13.sp)
                    else bucket.credits?.let { balance ->
                        val number = balance.toBigDecimalOrNull()?.setScale(2, RoundingMode.DOWN)?.stripTrailingZeros()?.toPlainString() ?: balance.take(48)
                        Text("点数余额：$number", fontSize = 13.sp)
                    }
                }
            }
            Button({ vm.refreshQuota() }, enabled = state.connected && !state.quotaLoading, modifier = Modifier.fillMaxWidth()) { Text("刷新额度") }
        }
    }
}

@Composable
private fun SettingsEditor(id: String, current: ModelSettings, models: List<ModelOption>, enabled: Boolean, onSave: (ModelSettings) -> Unit) {
    var baseline by remember(id) { mutableStateOf(current) }
    var draft by remember(id) { mutableStateOf(current) }
    val conflict = baseline != current && draft != baseline && draft != current
    LaunchedEffect(current) {
        if (draft == baseline || draft == current) {
            baseline = current
            draft = current
        }
    }
    if (conflict) {
        Text("开发机设置已变化。请确认后再应用本次选择。", color = MaterialTheme.colorScheme.error)
        TextButton({ draft = current; baseline = current }) { Text("采用开发机设置") }
        TextButton({ baseline = current }) { Text("保留我的选择") }
    }
    var expandModels by remember { mutableStateOf(false) }
    val option = models.firstOrNull { it.id == draft.model }
    val effective = draft.copy(effort = draft.effort ?: option?.defaultEffort)
    Box {
        OutlinedButton({ expandModels = true }, Modifier.fillMaxWidth(), enabled = enabled) {
            Text((option?.name ?: draft.model) + " ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expandModels, { expandModels = false }, Modifier.heightIn(max = 320.dp)) {
            models.forEach { model ->
                DropdownMenuItem(text = { Text(model.name) }, onClick = {
                    draft = draft.copy(model = model.id, effort = draft.effort?.takeIf { it in model.efforts } ?: model.defaultEffort,
                        tier = draft.tier.takeIf { tier -> tier == "default" || model.speeds.any { it.id == tier } } ?: "default")
                    expandModels = false
                })
            }
        }
    }
    Text("思考深度", style = MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        option?.efforts?.forEach { effort -> SelectionChip(effective.effort == effort, { draft = draft.copy(effort = effort) }, effortLabel(effort), enabled) }
    }
    if (effective.effort == "ultra") Text("Ultra 模式支持自动拆分并委派子任务。", fontSize = 12.sp)
    Text("执行速度", style = MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SelectionChip(draft.tier == "default", { draft = draft.copy(tier = "default") }, "标准", enabled)
        option?.speeds?.forEach { speed -> SelectionChip(draft.tier == speed.id, { draft = draft.copy(tier = speed.id) }, speed.name, enabled) }
    }
    Text("加速档会增加额度消耗，具体支持情况以开发机和账号为准。", fontSize = 12.sp)
    Button({ onSave(effective) }, Modifier.fillMaxWidth(), enabled = enabled && !conflict && baseline == current && effective != current && option != null && effective.effort in option.efforts &&
        (effective.tier == "default" || option.speeds.any { it.id == effective.tier })) { Text("应用到当前会话") }
}
