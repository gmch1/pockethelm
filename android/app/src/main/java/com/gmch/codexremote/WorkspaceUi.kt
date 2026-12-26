package com.gmch.codexremote

import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import com.gmch.codexremote.app.LocalEngineDescriptors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import kotlinx.coroutines.delay
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/** Both engines adapt data and actions into these components; layout never depends on engine. */
internal data class WorkspaceSession(val id: String, val title: String, val path: String, val project: String,
    val status: String, val updatedAt: Long, val group: String = path, val preview: String = "",
    val running: Boolean = status == "执行中", val priority: Int = 0,
    val pinned: Boolean = false, val unread: Boolean = false)
internal fun SessionInfo.workspace(cached: Boolean = false) = WorkspaceSession(id, title, cwd, project,
    if (cached) "" else status, updatedAt * 1000, preview = preview.take(180).trim(), running = !cached && runtime == "active")

internal fun UiState.directory(): List<WorkspaceSession> {
    val input = prompts.filterNot { it.sent }.mapTo(hashSetOf()) { it.threadId }
    val waiting = approvals.filterNot { it.sent }.mapTo(hashSetOf()) { it.threadId }
    return sessions.map { info ->
        val row = info.workspace(sessionsCached || !connected).copy(pinned = info.id in pins, unread = info.unread)
        when {
            info.id in input -> row.copy(status = "等待输入", priority = 3)
            info.id in waiting -> row.copy(status = "待应答", priority = 3)
            info.waitingForInput || info.waitingForApproval -> row.copy(priority = 3)
            info.id in pendingSessions -> row.copy(status = "待确认", priority = 3)
            row.running -> row.copy(priority = 2)
            else -> row
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceScaffold(title: String, subtitle: String = "", chat: Boolean = false, tab: Int = 0, busy: Boolean = false,
    back: () -> Unit = {}, refresh: () -> Unit = {}, selectTab: (Int) -> Unit = {},
    engine: Pair<String, (String) -> Unit>? = null,
    actions: @Composable RowScope.() -> Unit = {},
    overflow: List<Pair<String, () -> Unit>> = emptyList(),
    content: @Composable () -> Unit) {
    val compact = LocalConfiguration.current.screenHeightDp < 480
    Scaffold(containerColor = MaterialTheme.colorScheme.surface, contentWindowInsets = WindowInsets.navigationBars,
        topBar = {
            if (chat) {
                Column {
                    ChatTopBar(title, subtitle, busy, back, refresh, actions, overflow)
                    // Reserve the same height when loading, so titles and content never jump.
                    Box(Modifier.fillMaxWidth().height(2.dp)) { if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) }
                }
            } else Column {
                TopAppBar(windowInsets = WindowInsets(0, 0, 0, 0), expandedHeight = if (compact) 48.dp else 64.dp,
                    title = { Column {
                        if (!compact && subtitle.isNotBlank()) Text(subtitle, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(title, fontSize = if (compact) 18.sp else 22.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } },
                    actions = {
                        if (engine != null) EngineTabs(engine.first, engine.second, small = true)
                        IconButton(refresh, enabled = !busy) { Icon(Icons.Outlined.Refresh, "刷新") }
                        actions()
                    })
                // Reserve the same height when loading, so titles and content never jump.
                Box(Modifier.fillMaxWidth().height(2.dp)) { if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
        }, bottomBar = { if (!chat) WorkspaceNavBar(tab, selectTab) }) { padding -> Column(Modifier.fillMaxSize().padding(padding).imePadding()) { content() } }
}

/**
 * Codex-app chat top bar (原型 codex-chat): floating circular back/refresh buttons around a
 * white title pill with the working directory as the secondary line; the overflow menu
 * carries engine-specific entries (rename, engine info).
 */
@Composable
private fun ChatTopBar(title: String, subtitle: String, busy: Boolean, back: () -> Unit, refresh: () -> Unit,
    actions: @Composable RowScope.() -> Unit, overflow: List<Pair<String, () -> Unit>>) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CircleIconButton(back, Icons.AutoMirrored.Outlined.ArrowBack, "返回会话")
        Spacer(Modifier.width(8.dp))
        Surface(Modifier.weight(1f), shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 7.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) Text(subtitle, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(8.dp))
        CircleIconButton(refresh, Icons.Outlined.Refresh, "刷新", enabled = !busy)
        actions()
        if (overflow.isNotEmpty()) Box {
            CircleIconButton({ menu = true }, Icons.Outlined.MoreVert, "更多")
            DropdownMenu(menu, { menu = false }) {
                overflow.forEach { (label, action) -> DropdownMenuItem({ Text(label) }, { menu = false; action() }) }
            }
        }
    }
}

/** Codex floating circular icon button used across the chat chrome. */
@Composable
internal fun CircleIconButton(onClick: () -> Unit, icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String, enabled: Boolean = true) {
    Surface(onClick = onClick, enabled = enabled, shape = CircleShape,
        color = if (enabled) MaterialTheme.colorScheme.surfaceContainerLowest else MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.size(36.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, description, Modifier.size(18.dp),
                tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun WorkspaceNavBar(tab: Int, selectTab: (Int) -> Unit) {
    val compact = LocalConfiguration.current.screenHeightDp < 480
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.navigationBarsPadding().height(if (compact) 56.dp else 64.dp), windowInsets = WindowInsets(0, 0, 0, 0)) {
        // Keep the connection route ID stable for saved pages from older builds.
        listOf(Triple(0, "会话", Icons.Outlined.Forum), Triple(2, "连接", Icons.Outlined.Dns)).forEach { (id, label, icon) ->
            NavigationBarItem(tab == id, { selectTab(id) }, icon = { Icon(icon, label, Modifier.size(22.dp)) },
                alwaysShowLabel = false,
                colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primary,
                    selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant))
        }
    }
}

@Composable
internal fun WorkspaceError(error: String?, dismiss: () -> Unit, detail: (String, String) -> Unit) {
    error ?: return
    Surface(color = Color(0xfff9ebe5), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(error, Modifier.weight(1f), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            IconButton({ detail("连接与执行信息", error) }) { Icon(Icons.Outlined.Info, "详细信息") }
            IconButton(dismiss) { Icon(Icons.Outlined.Close, "关闭错误") }
        }
    }
}

/**
 * Shared list page for both engines (原型 codex-list-v2): a two-row top — engine switch /
 * search / create over project filter / count / list menu — then a flat cross-project list.
 * Filters and scroll position are rememberSaveable per engine instance; offline keeps the
 * cached rows readable without status or live marks, with one reconnect banner.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceListPage(engine: String, onEngine: (String) -> Unit,
    sessions: List<WorkspaceSession>, connected: Boolean, busy: Boolean,
    canCreate: Boolean, canOpen: Boolean,
    open: (String) -> Unit, create: (String) -> Unit, reconnect: () -> Unit, refresh: suspend () -> Boolean,
    addProject: (() -> Unit)?, error: String?, dismissError: () -> Unit, detail: (String, String) -> Unit,
    selectTab: (Int) -> Unit, more: (() -> Unit)? = null, remote: CodexSearch? = null, archives: (() -> Unit)? = null, topExtra: @Composable () -> Unit = {}) {
    // Transient gesture state must not be restored after navigation. Only manual
    // requests own the spinner; paging, automatic ticks and connecting do not.
    val pull = remember(engine, connected) { PullToRefreshState() }
    var refreshing by remember(pull) { mutableStateOf(false) }
    var refreshResult by remember(pull) { mutableStateOf<Boolean?>(null) }
    val requestRefresh = {
        if (connected && !busy && !refreshing) {
            refreshResult = null
            refreshing = true
        }
    }
    LaunchedEffect(pull, refreshing) {
        if (refreshing) {
            try {
                refreshResult = refresh()
            } finally {
                refreshing = false
            }
        } else if (pull.distanceFraction > 0f) {
            pull.animateToHidden()
        }
    }
    LaunchedEffect(pull, refreshResult) {
        if (refreshResult != null) {
            delay(1800)
            refreshResult = null
        }
    }
    var search by rememberSaveable { mutableStateOf("") }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var projectPath by rememberSaveable { mutableStateOf("") }
    var newestFirst by rememberSaveable { mutableStateOf(true) }
    var prioritize by rememberSaveable { mutableStateOf(false) }
    var onlyRunning by rememberSaveable { mutableStateOf(false) }
    var onlyWaiting by rememberSaveable(engine) { mutableStateOf(false) }
    var showProjects by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val searchFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val searchingWithKeyboard = showSearch && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val compactSearch = searchingWithKeyboard && LocalConfiguration.current.screenHeightDp < 480
    LaunchedEffect(showSearch) { if (showSearch) searchFocus.requestFocus() }
    val criteria = listOf(search, projectPath, newestFirst, onlyRunning, onlyWaiting, prioritize)
    var appliedCriteria by remember { mutableStateOf(criteria) }
    LaunchedEffect(criteria) {
        // Apply the reset on the next measure, overriding LazyColumn's stable-key
        // preservation when sorting changes the item provider in the same frame.
        // Initial/restored filters keep their saved position.
        if (appliedCriteria != criteria) {
            list.requestScrollToItem(0)
            appliedCriteria = criteria
        }
    }
    // An empty result must not silently change the project used for creation.
    val activeProject = projectPath
    val term = search.trim()
    val searchingRemote = remote != null && connected && term.isNotEmpty()
    var hits by remember(remote, term, connected) { mutableStateOf<SearchPage?>(null) }
    var queryError by remember(remote, term, connected) { mutableStateOf<String?>(null) }
    var searching by remember(remote, term, connected) { mutableStateOf(false) }
    var pageRequest by remember(remote, term, connected) { mutableIntStateOf(0) }
    LaunchedEffect(remote, term, connected, pageRequest) {
        if (!searchingRemote) return@LaunchedEffect
        searching = true
        queryError = null
        try {
            if (pageRequest == 0) delay(300)
            val before = hits
            val page = remote.read(term, before?.next)
            hits = page.copy(matches = (before?.matches.orEmpty() + page.matches).distinctBy { it.id },
                titleOnly = before?.titleOnly == true || page.titleOnly)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { queryError = "远程搜索未完成" }
        finally { searching = false }
    }
    val matches = hits?.matches.orEmpty()
    val remoteRows = matches.map { it.workspace() }
    val catalog = (sessions + remoteRows).distinctBy { it.id }
    val sources = if (searchingRemote) {
        (selectSessions(sessions, term, "", false, true) + remoteRows).distinctBy { it.id }
    } else sessions
    val scoped = selectSessions(sources, if (searchingRemote) "" else term, activeProject, false, newestFirst,
        prioritize)
    val filtered = when {
        onlyRunning -> scoped.filter { it.running }
        onlyWaiting -> scoped.filter { it.priority == 3 }
        else -> scoped
    }
    val projects = remember(catalog) {
        catalog.groupBy { it.group }.map { (group, rows) ->
            val row = rows.first()
            WorkspaceProject(group, row.path, row.project.ifBlank { row.path.trimEnd('/').substringAfterLast('/') }, rows.size)
        }.sortedWith(compareByDescending<WorkspaceProject> { it.count }.thenBy { it.name })
    }
    val filtersActive = search.isNotBlank() || activeProject.isNotEmpty() || onlyRunning || onlyWaiting
    BackHandler(enabled = showSearch) { showSearch = false; search = "" }
    Scaffold(containerColor = MaterialTheme.colorScheme.surface, contentWindowInsets = WindowInsets.navigationBars,
        bottomBar = { if (!searchingWithKeyboard) WorkspaceNavBar(tab = 0, selectTab = selectTab) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            Row(Modifier.fillMaxWidth().height(if (compactSearch) 48.dp else 56.dp).padding(start = 16.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (showSearch) {
                    IconButton({ showSearch = false; search = "" }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "退出搜索") }
                    Row(Modifier.weight(1f).height(40.dp).padding(start = 4.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(12.dp))
                        .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicTextField(search, { search = it }, Modifier.weight(1f).focusRequester(searchFocus), singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus(); keyboard?.hide() }),
                            textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            decorationBox = { inner ->
                                Box { if (search.isEmpty()) Text("搜索会话或项目", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); inner() }
                            })
                        IconButton({ search = "" }, Modifier.size(36.dp)) { Icon(Icons.Outlined.Close, "清空搜索", Modifier.size(18.dp)) }
                    }
                } else {
                    EngineTabs(engine, onEngine)
                    Spacer(Modifier.weight(1f))
                    IconButton({ showSearch = true }, enabled = sessions.isNotEmpty() || remote != null && connected) { Icon(Icons.Outlined.Search, "搜索会话") }
                    IconButton({ create(activeProject) }, enabled = canCreate) {
                        Box(Modifier.size(34.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(17.dp)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Add, "新建会话", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (!compactSearch) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val waiting = scoped.count { it.priority == 3 }
                val filters = listOf("全部", "运行中", if (waiting > 0) "待处理 $waiting" else "待处理")
                filters.forEachIndexed { index, label ->
                    val selected = when (index) { 1 -> onlyRunning; 2 -> onlyWaiting; else -> !onlyRunning && !onlyWaiting }
                    FilterChip(selected, { onlyRunning = index == 1; onlyWaiting = index == 2 },
                        label = { Text(label) }, border = null, shape = RoundedCornerShape(12.dp))
                }
            }
            val lineColor = MaterialTheme.colorScheme.outlineVariant
            if (!compactSearch) Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 4.dp)
                .drawBehind { drawLine(lineColor, Offset(0f, size.height), Offset(size.width, size.height), 1f) },
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).fillMaxHeight().clickable(onClickLabel = "选择项目") { showProjects = true }
                    .semantics { contentDescription = "筛选项目" }.padding(horizontal = 0.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Icon(Icons.Outlined.Folder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    val label = projects.firstOrNull { it.key == activeProject }?.name
                        ?: activeProject.trimEnd('/').substringAfterLast('/')
                    Text(if (activeProject.isEmpty()) "全部项目" else label, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(when {
                    refreshing -> "刷新中…"
                    refreshResult == true -> "已刷新"
                    refreshResult == false -> "刷新未完成"
                    else -> "${filtered.size} 个会话"
                }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = 12.sp,
                    color = when {
                        refreshResult == false -> MaterialTheme.colorScheme.error
                        refreshing || refreshResult == true -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    })
                Box {
                    IconButton({ showMenu = true }) { Icon(Icons.Outlined.MoreVert, "列表菜单", Modifier.size(20.dp)) }
                    DropdownMenu(showMenu, { showMenu = false }) {
                        DropdownMenuItem({ Text("刷新") }, { showMenu = false; requestRefresh() }, enabled = connected && !busy && !refreshing,
                            leadingIcon = { Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp)) })
                        HorizontalDivider()
                        if (archives != null) DropdownMenuItem({ Text("已归档会话") },
                            { showMenu = false; archives() }, enabled = connected)
                        DropdownMenuItem({ Text("最近活动优先") }, { showMenu = false; newestFirst = true },
                            trailingIcon = { if (newestFirst) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) })
                        DropdownMenuItem({ Text("较早活动优先") }, { showMenu = false; newestFirst = false },
                            trailingIcon = { if (!newestFirst) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) })
                        HorizontalDivider()
                        if (engine == "codex") DropdownMenuItem({ Text("待处理和运行中置顶") },
                            { showMenu = false; prioritize = !prioritize },
                            trailingIcon = { if (prioritize) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) })
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(2.dp)) { if (busy || searching) LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (queryError != null) TextButton({ pageRequest++ }, enabled = !searching) { Text("搜索失败，点此重试") }
            if (hits?.titleOnly == true) Text("这台电脑只能按标题搜索", Modifier.padding(horizontal = 16.dp), fontSize = 12.sp)
            if (!connected) OfflineBanner(busy, reconnect)
            WorkspaceError(error, dismissError, detail)
            topExtra()
            Box(Modifier.weight(1f).fillMaxWidth().pullToRefresh(
                isRefreshing = refreshing, state = pull, enabled = connected && !busy, onRefresh = requestRefresh)) {
                LazyColumn(Modifier.fillMaxSize(), state = list) {
                    if (filtered.isEmpty()) item(key = "empty") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 72.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(when {
                                searching -> "正在搜索开发机…"
                                queryError != null -> "当前已加载会话里没找到"
                                searchingRemote && hits?.next != null -> "本页没找到，可继续加载"
                                !searchingRemote && filtersActive && more != null -> "当前已加载会话里没找到，可继续加载"
                                onlyWaiting && term.isEmpty() -> "暂无待处理会话"
                                onlyRunning && term.isEmpty() -> "暂无运行中任务"
                                filtersActive -> "没有匹配的会话"
                                sessions.isNotEmpty() -> "没有匹配的会话"
                                busy -> "正在加载会话…"
                                !connected -> "连接后加载会话"
                                error != null -> "会话加载失败"
                                else -> "暂无会话"
                            }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (filtersActive) TextButton({ search = ""; projectPath = ""; onlyRunning = false; onlyWaiting = false }) { Text("清除筛选") }
                            if (error != null && !busy) TextButton(requestRefresh, enabled = connected && !refreshing) { Text("重试") }
                        }
                    }
                    items(filtered, key = { it.id }) { row ->
                        ConversationRow(row, canOpen) {
                            val match = matches.firstOrNull { it.id == row.id }
                            if (match != null && remote != null && sessions.none { it.id == row.id }) remote.open(match)
                            else open(row.id)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    }
                    if (searchingRemote && hits?.next != null && queryError == null) item {
                        TextButton({ pageRequest++ }, Modifier.fillMaxWidth(), enabled = !searching) { Text("加载更多搜索结果") }
                    }
                    if (!searchingRemote && more != null) item { TextButton(more, Modifier.fillMaxWidth(), enabled = connected && !busy && !refreshing) { Text("加载更多会话") } }
                    item { Spacer(Modifier.height(8.dp)) }
                }
                if (connected && (refreshing || pull.distanceFraction > 0f)) {
                    PullToRefreshDefaults.Indicator(state = pull, isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter).semantics { contentDescription = "下拉刷新指示器" })
                }
            }
        }
    }
    if (showProjects) ProjectPickerSheet(projects, activeProject, { projectPath = it; showProjects = false },
        addProject?.let { add -> { showProjects = false; add() } },
        enabled = connected && !busy, close = { showProjects = false })
}

@Composable
private fun OfflineBanner(busy: Boolean, reconnect: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).background(Color(0xfff8f0df))
        .padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.CloudOff, null, Modifier.size(14.dp), tint = Color(0xff805c22))
        Text("已离线 · 显示缓存", Modifier.padding(start = 7.dp), fontSize = 11.sp, color = Color(0xff805c22))
        Spacer(Modifier.weight(1f))
        TextButton(reconnect, enabled = !busy, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text("重新连接", fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Engine switch keeps one-tap access without owning a whole row (原型 toolbar row). */
@Composable
internal fun EngineTabs(engine: String, onEngine: (String) -> Unit, small: Boolean = false) {
    val engines = LocalEngineDescriptors.current
    if (engines.size == 1) {
        if (!small) Text(engines.single().label, style = MaterialTheme.typography.titleLarge)
        return
    }
    Row(Modifier.height(48.dp).selectableGroup(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        engines.forEach { (id, label) ->
            val active = id == engine
            Box(Modifier.height(44.dp).widthIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                .selectable(active, role = Role.Tab) { if (!active) onEngine(id) }
                .padding(horizontal = if (small) 9.dp else 14.dp), contentAlignment = Alignment.Center) {
                Text(label, fontSize = if (small) 12.sp else 14.sp, maxLines = 1,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Project filter as a bottom panel: names over paths, counts, and the directory picker at the end. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectPickerSheet(projects: List<WorkspaceProject>, selected: String,
    choose: (String) -> Unit, addProject: (() -> Unit)?, enabled: Boolean, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("选择项目", Modifier.weight(1f).padding(start = 4.dp), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                IconButton(close) { Icon(Icons.Outlined.Close, "关闭项目列表") }
            }
            Spacer(Modifier.height(6.dp))
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item { SheetOption(selected.isEmpty(), onClick = { choose("") }) {
                    Box(Modifier.size(32.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(9.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.GridView, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("全部项目", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("查看所有项目的最近会话", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("${projects.sumOf { it.count }}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } }
                items(projects, key = { it.key }) { (key, path, name, count) ->
                    SheetOption(selected == key, onClick = { choose(key) }) {
                        Box(Modifier.size(32.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(9.dp)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Folder, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(name, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(path, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text("$count", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (addProject != null) {
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(addProject, Modifier.fillMaxWidth(), enabled = enabled) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("添加项目")
                }
            }
        }
    }
}

@Composable
private fun SheetOption(selected: Boolean, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp)
        .background(if (selected) Color(0xffe8f1e9) else Color.Transparent, RoundedCornerShape(12.dp))
        .clickable(onClickLabel = if (selected) "已选中" else null, onClick = onClick)
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        content()
        if (selected) Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/** Captures the scope at launch, before Android may pause/recreate the picker UI. */
@Composable
internal fun rememberAttachmentPicker(scope: () -> String,
    picked: (android.net.Uri, String, String?, String) -> Unit): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current
    val processor = remember(context) { ImageProcessor(context) }
    val jobs = rememberCoroutineScope()
    var pendingScope by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        val token = pendingScope
        pendingScope = null
        if (uri != null && token != null) jobs.launch {
            val info = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { processor.sourceInfo(uri) }
            picked(uri, info.first, info.second, token)
        }
    }
    return { pendingScope = scope(); launcher.launch(androidx.activity.result.PickVisualMediaRequest(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

/** One selectable entry of the composer settings menu (Codex 式模型/力度菜单). */
internal data class ComposerSetting(
    val group: String, val value: String, val label: String,
    val current: Boolean, val enabled: Boolean = true, val choose: () -> Unit
)

private fun composerSettingsSummary(settings: List<ComposerSetting>) =
    settings.filter { it.current }.map { it.label }.distinct().joinToString(" · ")
        .ifBlank { "设置" }

@Composable
internal fun ComposerSettingsChip(settings: List<ComposerSetting>) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center) {
        Surface(onClick = { expanded = true }, shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Outlined.Bolt, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(composerSettingsSummary(settings), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
        DropdownMenu(expanded, { expanded = false }) {
            settings.forEachIndexed { index, entry ->
                if (entry.group != settings.getOrNull(index - 1)?.group) {
                    Text(entry.group, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
                DropdownMenuItem(text = { Text(entry.label, fontSize = 14.sp) },
                    onClick = { expanded = false; entry.choose() }, enabled = entry.enabled,
                    trailingIcon = { if (entry.current) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) })
            }
        }
    }
}

/**
 * Status line only: stop lives in the composer's stop button (Codex style, task
 * 2026-11-18-codex-chat-restyle), so the header never stacks a second action row.
 */
@Composable
internal fun ChatRunHeader(run: AgentRun, label: String, cached: Boolean, connected: Boolean) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (cached) Text("上次内容 · ${if (connected) "正在同步" else "离线可阅读"}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
            RunStatusRow(run, agentRunLabel(run, label), Modifier.weight(1f))
        }
    }
}

/**
 * Shared compact entry for pending interactions on both engines: one line under the run
 * header with the pending count; full content and answer controls open in a bottom sheet,
 * so nothing is stacked over the timeline.
 */
@Composable
internal fun InteractionBanner(label: String, count: Int, onClick: () -> Unit) {
    Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).floatPanel()) {
        Row(Modifier.fillMaxWidth().clickable(onClickLabel = "查看待交互内容", onClick = onClick)
            .heightIn(min = 38.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.PanToolAlt, null, Modifier.size(14.dp), tint = Color(0xff8a5a00))
            Spacer(Modifier.width(6.dp))
            Text("等你确认 · $label", Modifier.weight(1f), fontSize = 12.sp, color = Color(0xff6b4700),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp), tint = Color(0xff8a5a00))
        }
    }
}

/** Trigger once per approach. A short window, a slow connection, or a failed request
 * must never turn into a loop fetching every page while the user is standing still. */
@Composable
internal fun EarlierMessages(
    list: androidx.compose.foundation.lazy.LazyListState, atStart: Boolean,
    enabled: Boolean, loading: Boolean, failed: Boolean, auto: Boolean = true, load: () -> Unit
) {
    val near by remember(list, atStart) {
        derivedStateOf {
            val layout = list.layoutInfo
            if (layout.totalItemsCount == 0) false
            else if (atStart) list.firstVisibleItemIndex <= 5
            else (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) >= layout.totalItemsCount - 4
        }
    }
    val edge by remember(list, atStart) {
        derivedStateOf { if (atStart) !list.canScrollBackward else !list.canScrollForward }
    }
    var requested by remember(list) { mutableStateOf(false) }
    LaunchedEffect(near, enabled, loading, failed, auto) {
        if (!near) requested = false
        else if (auto && enabled && !loading && !failed && !requested) {
            requested = true
            load()
        }
    }
    val shortWindow by remember(list) { derivedStateOf { !list.canScrollBackward && !list.canScrollForward } }
    if (near && (loading || failed || edge && (requested || shortWindow && !auto))) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            else TextButton(load, enabled = enabled) {
                Text(if (failed) "加载历史失败，点此重试" else "加载更早消息", fontSize = 13.sp)
            }
        }
    }
}

@Composable
internal fun ChatTimeline(agent: String, items: List<TimelineItem>, outgoing: List<OutgoingMessage>, queue: List<QueuedMessage>,
    hasMore: Boolean, loading: Boolean, error: String?, connected: Boolean, busy: Boolean,
    modifier: Modifier, history: () -> Unit, retry: () -> Unit, detail: (String, String) -> Unit,
    diff: String = "", removeQueued: ((QueuedMessage) -> Unit)? = null,
    promoteQueued: ((QueuedMessage) -> Unit)? = null,
    dismissFailed: ((OutgoingMessage) -> Unit)? = null,
    acknowledge: ((OutgoingMessage) -> Unit)? = null,
    queueLabel: String = "已排队", foldProcesses: Boolean = false, loadPhoto: PhotoLoader? = null,
    replyPhotos: ReplyPhotos? = null, olderLoading: Boolean = false, olderFailed: Boolean = false, running: Boolean = false,
    showDirectory: Boolean = false, closeDirectory: () -> Unit = {},
    inlineApprovals: List<PendingApproval> = emptyList(), chatState: UiState? = null) {
    val list = rememberLazyListState()
    // A deliberate jump applies only to this visit, not to the next open.
    var follow by remember { mutableStateOf(true) }
    var jump by remember { mutableStateOf<String?>(null) }
    val photoViewer = loadPhoto?.let { rememberPhotoViewer(it) }
    val all = remember(items, outgoing, queue) { readingRows(buildChatRows(items, outgoing, queue)) }
    val groups = remember(all, foldProcesses, replyPhotos?.paths) {
        if (foldProcesses) processGroups(all, replyPhotos?.paths) else emptyMap()
    }
    val rows = remember(all, groups) {
        if (groups.isEmpty()) all else {
            val hidden = groups.values.flatMap { it.drop(1) }.mapTo(hashSetOf()) { it.key }
            all.filterNot { it.key in hidden }
        }
    }
    val questions = remember(rows) { rows.filter { it.isUserRow } }
    val ime = WindowInsets.ime.getBottom(LocalDensity.current)
    val compact = ime > 0 || LocalConfiguration.current.screenHeightDp < 480
    LaunchedEffect(list) { list.interactionSource.interactions.collectLatest { interaction ->
        when (interaction) {
            is DragInteraction.Start -> follow = false
            is DragInteraction.Stop, is DragInteraction.Cancel -> {
                withFrameNanos { }; snapshotFlow { list.isScrollInProgress }.first { !it }; follow = !list.canScrollForward
            }
        }
    } }
    // TalkBack and mouse-wheel scrolling do not emit a DragInteraction.
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress && list.lastScrolledBackward }
            .collect { if (it) follow = false }
    }
    // Follow the measured end, including asynchronous Markdown, photos and IME
    // changes. Text deltas that do not change the layout need no scroll.
    LaunchedEffect(list, follow) {
        if (!follow) return@LaunchedEffect
        snapshotFlow {
            if (!list.isScrollInProgress && list.canScrollForward) list.layoutInfo.totalItemsCount else 0
        }.collect { count ->
            if (count > 0 && follow && !list.isScrollInProgress) list.scrollToItem(count - 1)
        }
    }
    LaunchedEffect(jump, rows, hasMore) {
        val index = rows.indexOfFirst { it.id == jump }
        if (jump != null && index >= 0) { list.scrollToItem(index); jump = null }
    }
    val contentVm = LocalCodexContent.current
    var selectedMessage by remember { mutableStateOf<ChatRow?>(null) }
    if (contentVm != null) selectedMessage?.let { selected ->
        MessageActions(selected, contentVm, editable = chatState != null && !chatState.editorLoading &&
            chatState.editorError == null && !chatState.sending) { selectedMessage = null }
    }
    var readingProcess by remember { mutableStateOf<Pair<TimelineItem, String>?>(null) }
    val inspectProcess: (TimelineItem, String) -> Unit = { item, title ->
        if (item.originalLength > 0 && contentVm != null) readingProcess = item to title
        else {
            val description = if (item.kind == "imageView") "助手在开发机查看了内部图片。需要这张图时，可让助手将它导出到当前项目的 artifacts 目录。" else item.text
            detail(title, description)
        }
    }
    readingProcess?.let { (item, label) ->
        var full by remember(item.id) { mutableStateOf(item.text) }
        var title by remember(item.id) { mutableStateOf(label) }
        LaunchedEffect(item.id) {
            title = "正在读取完整内容…"
            try {
                full = checkNotNull(contentVm).readFullMessage(item)
                title = label
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                title = "全文加载失败，当前显示节选"
            }
        }
        TextReader(full, title, monospace = true) { readingProcess = null }
    }
    Column(modifier) {
        val canRead = connected && !busy && !loading
        if (showDirectory) UserMessageBar(rows.filter { it.isUserRow || it.item?.kind in setOf("agentMessage","plan") }, hasMore, olderLoading, canRead, compact, history,
            { follow = false; jump = it }, olderFailed, true, closeDirectory)
        if (chatState == null && questions.isNotEmpty() && (hasMore || !foldProcesses || questions.size > 1 || rows.size > 3))
            UserMessageBar(questions, hasMore, olderLoading, canRead, compact, history,
                { follow = false; jump = it }, olderFailed)
        if (hasMore) {
            // Only the sync layer fills the opening window. Asynchronous Markdown
            // can briefly measure as empty before the first scroll to the tail.
            EarlierMessages(list, atStart = true, enabled = canRead, auto = !follow,
                loading = olderLoading, failed = olderFailed, load = history)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = if (compact) 4.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 14.dp)) {
            when (timelineView(rows.size, loading, error)) {
                TimelineView.Loading -> item { Text("正在加载会话内容…", fontSize = 12.sp) }
                TimelineView.Error -> item { Column {
                    Text("会话内容加载失败：$error", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    TextButton(retry, enabled = connected && !busy) { Text("重试") }
                } }
                TimelineView.Empty -> item {
                    if (contentVm != null && chatState != null && !running && inlineApprovals.isEmpty() && !compact &&
                        chatState.connected && !chatState.editorLoading && chatState.draft.isEmpty()) {
                        Box(Modifier.fillParentMaxHeight(.92f), contentAlignment = Alignment.Center) {
                            EmptyConversation(chatState.selected?.project.orEmpty(), contentVm::appendDraft)
                        }
                    } else if (running && inlineApprovals.isEmpty()) Text("任务执行中，等待开发机返回内容…", fontSize = 13.sp)
                }
                TimelineView.Content -> {}
            }
            items(rows, key = { it.key }) { row ->
                when (chatRowRenderKind(row, replyPhotos?.paths)) {
                    "userBubble" -> {
                        val photos = row.photos?.takeIf { loadPhoto != null }
                        val caption = photos?.caption ?: row.text
                        val receipt = when {
                            row.outgoing != null -> outgoingStatusLabel(row.outgoing)
                            row.queued != null -> queueLabel
                            else -> ""
                        }
                        val actions = when {
                            row.outgoing != null -> outgoingBubbleActions(row.outgoing, dismissFailed, acknowledge)
                            row.queued != null -> queuedBubbleActions(row.queued, connected && !busy, promoteQueued, removeQueued)
                            else -> emptyList()
                        }
                        UserBubble(caption, receipt, row.outgoing?.state in setOf(OutgoingState.FAILED, OutgoingState.UNCERTAIN),
                            actions, caption.length > 24_000 && row.item == null, photos?.ids.orEmpty(), row.clientId, photoViewer,
                            if (contentVm != null && caption.isNotBlank()) ({ selectedMessage = row }) else null, detail)
                        row.item?.takeIf { it.originalLength > 0 || caption.length > 24_000 }?.let { LongMessage(it, "你的消息") }
                    }
                    "image" -> {
                        val image = row.item!!
                        val file = replyPhotos?.paths?.nativeImage(image.entityId)
                        Column {
                            Text(image.text, style = MaterialTheme.typography.labelMedium)
                            if (file != null) {
                                PhotoGallery(listOf(file), image.id, replyPhotos.viewer, reply = true)
                                FileCard(file)
                            } else if (image.entityId.isNotBlank()) {
                                Text("图片尚未导出。请让助手将图片保存到当前项目的 artifacts 目录并重新发送。")
                            }
                        }
                    }
                    "reasoningHeader" -> ReasoningHeader(row.item!!, detail)
                    "agentParagraph" -> AgentParagraph(row.item!!,
                        agent = if (row.item.kind == "plan") "计划" else agent, replyPhotos = replyPhotos,
                        onActions = if (contentVm != null) ({ selectedMessage = row }) else null, detail = detail)
                    "processRow" -> {
                        val group = groups[row.key]
                        if (group == null) ProcessRow(row.item!!, detail, inspectProcess) else ProcessGroup(group, detail, inspectProcess)
                    }
                    else -> {}
                }
            }
            if (diff.isNotBlank()) item { OutlinedButton({ detail("本轮改动", diff) }, Modifier.fillMaxWidth()) { Text("查看本轮修改") } }
            if (chatState != null && contentVm != null) {
                items(inlineApprovals, key = { "approve-${it.generation}-${it.key}" }) { approval ->
                    ApprovalCard(approval, chatState, contentVm::decide, contentVm::readFullMessage)
                }
            }
            item(key = "tail") { Spacer(Modifier.height(1.dp)) }
        }
        if (!follow) FilledTonalButton({ jump = null; follow = true }, Modifier.align(Alignment.CenterHorizontally)) {
            Icon(Icons.Outlined.ArrowDownward, null, Modifier.size(16.dp))
            Text("回到最新")
        }
    }
}

/** Menu entry of a user bubble; destructive entries render in the error color. */
internal data class UserBubbleAction(val label: String, val destructive: Boolean = false,
    val enabled: Boolean = true, val promote: Boolean = false, val action: () -> Unit)

/** Codex-style user message: a right-aligned white pill with an inline overflow menu. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun UserBubble(text: String, receipt: String, receiptFailed: Boolean,
    actions: List<UserBubbleAction>, truncated: Boolean,
    photoIds: List<String> = emptyList(), clientId: String = "", photoViewer: PhotoViewer? = null,
    onActions: (() -> Unit)? = null, detail: (String, String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        val hasPhotos = photoIds.isNotEmpty() && photoViewer != null
        Column(Modifier.widthIn(max = 306.dp).clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .combinedClickable(onClickLabel = if (truncated) "查看完整内容" else null,
                onClick = { if (truncated) detail("你", text) },
                onLongClickLabel = "消息操作",
                onLongClick = onActions ?: { if (actions.isNotEmpty()) menu = true })
            .padding(if (hasPhotos) 6.dp else 10.dp),
            horizontalAlignment = Alignment.End) {
            if (hasPhotos) PhotoGallery(photoIds, clientId, checkNotNull(photoViewer))
            if (text.isNotBlank() || actions.isNotEmpty()) Row(
                Modifier.padding(horizontal = if (hasPhotos) 6.dp else 2.dp, vertical = if (hasPhotos) 4.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (text.isNotBlank()) Box(Modifier.weight(1f, fill = false)) {
                    Text(boundedText(text, 24_000), fontSize = 16.sp, lineHeight = 25.sp,
                        color = MaterialTheme.colorScheme.onSurface)
                }
                if (actions.isNotEmpty()) Box {
                    Icon(Icons.Outlined.MoreHoriz, "消息操作",
                        Modifier.size(36.dp).clickable(role = Role.Button, onClickLabel = "消息操作") { menu = true }.padding(6.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    DropdownMenu(menu, { menu = false }) {
                        actions.forEach { entry ->
                            DropdownMenuItem(text = { Text(entry.label, color = if (entry.destructive)
                                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) },
                                leadingIcon = if (entry.promote) ({
                                    Icon(Icons.AutoMirrored.Outlined.Redo, null, tint = MaterialTheme.colorScheme.primary)
                                }) else null,
                                onClick = { menu = false; entry.action() }, enabled = entry.enabled)
                        }
                    }
                }
            }
        }
        if (receipt.isNotBlank()) Text(receipt, fontSize = 10.sp,
            color = if (receiptFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, end = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Local records only: removing a failed record or acknowledging a send never touches the engine. */
private fun outgoingBubbleActions(message: OutgoingMessage,
    dismissFailed: ((OutgoingMessage) -> Unit)?, acknowledge: ((OutgoingMessage) -> Unit)?): List<UserBubbleAction> =
    buildList {
        if (message.state == OutgoingState.FAILED && dismissFailed != null)
            add(UserBubbleAction("移除失败记录", destructive = true) { dismissFailed(message) })
        if (message.state == OutgoingState.UNCERTAIN && acknowledge != null)
            add(UserBubbleAction("我已检查") { acknowledge(message) })
    }

/** Show promotion before destructive removal. */
private fun queuedBubbleActions(queued: QueuedMessage, enabled: Boolean,
    promote: ((QueuedMessage) -> Unit)?,
    remove: ((QueuedMessage) -> Unit)?): List<UserBubbleAction> = buildList {
    if (promote != null) add(UserBubbleAction("立即发送", enabled = enabled, promote = true) { promote(queued) })
    if (remove != null) add(UserBubbleAction("移出队列", destructive = true, enabled = enabled) { remove(queued) })
}

/**
 * Reasoning summaries render as Codex-style bold headers: black when settled, gray while
 * streaming; tapping opens the full text in the detail sheet.
 */
@Composable
internal fun ReasoningHeader(item: TimelineItem, detail: (String, String) -> Unit) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Psychology, null, Modifier.size(26.dp)
            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(8.dp)).padding(4.dp),
            tint = MaterialTheme.colorScheme.primary)
        Text("思考 · " + item.text.trim(), Modifier.weight(1f).padding(horizontal = 8.dp), fontSize = 14.sp,
            maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, "展开思考", Modifier.size(18.dp))
    }
    if (expanded) Text("查看完整思考", Modifier.fillMaxWidth()
        .clickable(onClickLabel = "查看完整思考") { detail("思考摘要", item.text) }
        .padding(vertical = 4.dp),
        fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
        color = if (reasoningInProgress(item)) MaterialTheme.colorScheme.onSurfaceVariant
        else MaterialTheme.colorScheme.onSurface,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
}

/** Agent answers and plans read as plain paragraphs; long text still opens the detail sheet. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun AgentParagraph(item: TimelineItem, agent: String, replyPhotos: ReplyPhotos? = null, onActions: (() -> Unit)? = null, detail: (String, String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Box(if (onActions == null) Modifier else Modifier.combinedClickable(
            onLongClickLabel = "消息操作", onLongClick = onActions, onClick = {})) {
            MarkdownText(boundedText(item.text.ifBlank { "执行中…" }, 24_000), item.id, replyPhotos)
        }
        if (item.text.length > 24_000 || item.originalLength > 0) LongMessage(item, agent)
        if (item.kind == "plan") PlanActions(item)
    }
}

/** Codex-style single-line process row: leading verb, gray text, chevron into the detail sheet. */
@Composable
internal fun ProcessRow(
    item: TimelineItem,
    detail: (String, String) -> Unit,
    onInspect: ((TimelineItem, String) -> Unit)? = null
) {
    val failed = processStatusFailed(item.status)
    val icon = when (item.kind) {
        "commandExecution" -> Icons.Outlined.Terminal
        "fileChange" -> Icons.Outlined.Code
        "webSearch" -> Icons.Outlined.Search
        "mcpToolCall", "dynamicToolCall" -> Icons.Outlined.GridView
        else -> Icons.Outlined.Extension
    }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "查看完整内容") {
        val title = processRowTitle(item.kind, item.text)
        if (onInspect != null) onInspect(item, title)
        else {
            val description = if (item.kind == "imageView") "助手在开发机查看了内部图片。需要这张图时，可让助手将它导出到当前项目的 artifacts 目录。" else item.text
            detail(title, description)
        }
    }
        .padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp)).padding(4.dp),
            tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(9.dp))
        Text(processRowLabel(item), Modifier.weight(1f), fontSize = 13.sp,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.ChevronRight, "查看完整内容", Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Detail-sheet title for a process row, mirroring the former card headings. */
internal fun processRowTitle(kind: String, text: String): String {
    if (kind == "mcpToolCall" || kind == "dynamicToolCall") {
        val head = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (head.isNotBlank()) return head
    }
    return when (kind) {
        "commandExecution" -> "执行命令"; "fileChange" -> "文件修改"
        "imageView" -> "查看图片"
        "mcpToolCall", "dynamicToolCall" -> "工具调用"; "webSearch" -> "搜索"
        "collabAgentToolCall" -> "子任务"; "contextCompaction" -> "整理上下文"
        else -> kind
    }
}
