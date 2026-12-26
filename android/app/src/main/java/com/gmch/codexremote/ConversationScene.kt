package com.gmch.codexremote

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

internal fun Modifier.floatPanel(radius: Int = 24): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return background(Color(0x170e2147), shape).padding(bottom = 6.dp).clip(shape)
        .background(Color.White.copy(alpha = .82f))
}

/** A presentation range only. The quoted text remains part of the persisted draft. */
internal class DraftQuote {
    var prefix by mutableStateOf("")
        private set
    fun quote(vm: RemoteViewModel, passage: String) {
        val state = vm.state.value
        if (state.editorLoading || state.editorError != null || state.sending) return
        val rest = state.draft.removePrefix(prefix)
        prefix = passage.lineSequence().joinToString("\n") { "> $it" } + "\n\n"
        vm.draft(prefix + rest)
    }
    fun detach() { prefix = "" }
}

internal val LocalDraftQuote = staticCompositionLocalOf<DraftQuote?> { null }

@Composable
internal fun ConversationScene(state: UiState, vm: RemoteViewModel, rename: () -> Unit,
    create: () -> Unit, detail: (String, String) -> Unit) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme.copy(
        primary = Color(0xff4b66b4), onPrimary = Color.White,
        primaryContainer = Color(0xffdbe5fc), onPrimaryContainer = Color(0xff23355e),
        secondaryContainer = Color(0xffe3eafc), onSecondaryContainer = Color(0xff26344c),
        surface = Color(0xfff9faff), surfaceContainer = Color(0xffedf0f7),
        surfaceContainerHigh = Color(0xffe6eaf4), surfaceContainerLow = Color(0xfff1f4fb),
        surfaceVariant = Color(0xffeceff6), outlineVariant = Color(0xffd4daea),
        onSurface = Color(0xff202635), onSurfaceVariant = Color(0xff566075))
    val quote = remember(state.profile.identity, state.selected?.id) { DraftQuote() }
    LaunchedEffect(state.draft) { if (!state.draft.startsWith(quote.prefix)) quote.detach() }
    MaterialTheme(colorScheme = scheme) {
        ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
            ModalDrawerSheet {
                var query by remember { mutableStateOf("") }
                val current = state.selected?.id
                var filter by remember { mutableStateOf(SessionFilter.All) }
                var byProject by remember { mutableStateOf(false) }
                val folded = remember { mutableStateListOf<String>() }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("对话", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    IconButton({ byProject = !byProject }) {
                        Icon(if (byProject) Icons.Outlined.ViewList else Icons.Outlined.Folder,
                            if (byProject) "按时间显示" else "按项目分组")
                    }
                    Button({ scope.launch { drawer.close(); create() } }, enabled = state.connected && !state.busy) { Text("新建对话") }
                }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(12.dp), singleLine = true,
                    placeholder = { Text("搜索已加载的会话或项目") }, shape = RoundedCornerShape(24.dp))
                val sessions = remember(state.sessions, state.pins, state.approvals, state.prompts,
                    state.pendingSessions, state.blockedQueues, state.connected, state.sessionsCached, query) {
                    selectSessions(state.directory(), query, "", onlyRunning = false, newestFirst = true)
                }
                SessionFilters(sessions, filter) { filter = it }
                val visible = sessions.filter(filter::matches)
                LaunchedEffect(query, filter, byProject) { folded.clear() }
                key(query, filter, byProject) {
                    LazyColumn(Modifier.weight(1f)) {
                        if (visible.isEmpty()) item { Text("没有匹配的会话", Modifier.padding(20.dp)) }
                        sessionSections(visible, byProject, folded) { row ->
                            NavigationDrawerItem(
                                label = { Column {
                                    Text(row.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(listOf(row.project, row.status).filter { it.isNotBlank() }.joinToString(" · "),
                                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                } },
                                badge = { if (row.unread) Icon(Icons.Outlined.Circle, "未读", Modifier.size(9.dp),
                                    tint = MaterialTheme.colorScheme.primary) },
                                selected = row.id == current, modifier = Modifier.padding(horizontal = 10.dp),
                                onClick = { scope.launch {
                                    drawer.close()
                                    val latest = vm.state.value
                                    if (row.id != current && latest.selected?.id == current && !latest.busy)
                                        latest.sessions.find { it.id == row.id }?.let(vm::openThread)
                                } })
                        }
                    }
                }
                ListItem(headlineContent = { Text(state.profile.name.ifBlank { "开发机" }, maxLines = 1) },
                    supportingContent = { Text(state.status, maxLines = 1) },
                    leadingContent = { Icon(Icons.Outlined.Terminal, null) },
                    trailingContent = { Icon(Icons.Outlined.Settings, "连接设置") },
                    modifier = Modifier.clickable { scope.launch { drawer.close(); vm.tab(2) } })
                TextButton(vm::back, Modifier.fillMaxWidth()) { Text("全部会话与项目") }
            }
        }) {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(
                Color(0xffdce7ff), Color(0xffd4e1fd), Color(0xfff0f3fb), Color(0xffece9f8))))) {
                CompositionLocalProvider(LocalDraftQuote provides quote, LocalContentColor provides scheme.onSurface) {
                    CodexChat(state, vm, rename, create, { scope.launch { drawer.open() } }, detail)
                }
            }
        }
        BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
    }
}

@Composable
internal fun ChatCircle(icon: ImageVector, label: String, enabled: Boolean = true, click: () -> Unit) {
    IconButton(click, Modifier.floatPanel().size(44.dp), enabled = enabled) {
        Icon(icon, label, Modifier.size(21.dp))
    }
}

@Composable
internal fun EmptyConversation(project: String, fill: (String) -> Unit) {
    val hour = remember { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) }
    val greeting = when (hour) { in 5..11 -> "上午好"; in 12..17 -> "下午好"; else -> "晚上好" }
    val choices = listOf(
        Triple(Icons.Outlined.FolderOpen, "看看工作区", "阅读当前项目，介绍目录结构和主要入口。"),
        Triple(Icons.Outlined.Code, "写个脚本", "我想写一个脚本，用来"),
        Triple(Icons.Outlined.FactCheck, "检查改动", "审查当前未提交的改动，优先列出可能的回归。"),
        Triple(Icons.Outlined.BugReport, "排查问题", "帮我分析下面的问题，先定位原因：\n"))
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Explore, null, Modifier.size(42.dp), tint = Color(0xff899fdd))
        Text(greeting, fontSize = 26.sp, modifier = Modifier.padding(top = 10.dp))
        Text("今天想做点什么？", Modifier.padding(vertical = 6.dp), fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Codex · $project", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(26.dp))
        choices.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (icon, label, draft) ->
                    Row(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(Color(0x100e2147))
                        .clickable { fill(draft) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(31.dp).background(Color.White.copy(.5f), RoundedCornerShape(10.dp)).padding(6.dp),
                            tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            Text(when (label) {
                                "看看工作区" -> "了解项目结构"
                                "写个脚本" -> "自动处理任务"
                                "检查改动" -> "审查未提交代码"
                                else -> "分析错误原因"
                            }, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        Text("运行时可插话、排队，长按发送查看更多选项", Modifier.padding(top = 10.dp),
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageActions(row: ChatRow, vm: RemoteViewModel, editable: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    val quote = LocalDraftQuote.current
    var select by remember { mutableStateOf(false) }
    var text by remember(row) { mutableStateOf(row.photos?.caption ?: row.text) }
    val item = row.item
    var loading by remember(row) { mutableStateOf((item?.originalLength ?: 0) > 0) }
    var failed by remember(row) { mutableStateOf(false) }
    LaunchedEffect(row) {
        if (loading && item != null) {
            try { text = vm.readFullMessage(item) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { loading = false }
        }
    }
    if (select) { TextReader(text, "选择文字", close = close); return }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 10.dp)) {
            Text(text, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed) Text("全文读取失败，仅可选择当前节选", color = MaterialTheme.colorScheme.error)
            val ready = !loading && !failed && text.isNotBlank()
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            Surface(shape = RoundedCornerShape(22.dp), modifier = Modifier.padding(vertical = 14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer) {
                Column {
                    DropdownMenuItem({ Text("复制") }, { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)); close() },
                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, enabled = ready)
                    DropdownMenuItem({ Text("选择文字") }, { select = true },
                        leadingIcon = { Icon(Icons.Outlined.TextFields, null) }, enabled = !loading)
                    DropdownMenuItem({ Text("引用") }, {
                        quote?.quote(vm, text); close()
                    }, leadingIcon = { Icon(Icons.Outlined.FormatQuote, null) }, enabled = ready && editable)
                    if (row.isUserRow) DropdownMenuItem({ Text("填入草稿") }, { vm.appendDraft(text); close() },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) }, enabled = ready && editable)
                    DropdownMenuItem({ Text("分享") }, {
                        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                        context.startActivity(Intent.createChooser(share, "分享消息")); close()
                    }, leadingIcon = { Icon(Icons.Outlined.Share, null) }, enabled = ready && text.length <= 120000)
                }
            }
        }
    }
}
