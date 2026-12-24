package com.gmch.codexremote

import android.net.Uri
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmch.codexremote.app.AppViewModel
import com.gmch.codexremote.app.ConnectionScreen
import com.gmch.codexremote.engines.contract.EngineConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Cookie scope ignores ports. The app uses WebView only for DSH. Clear its login
// before the first request to another environment, even after process restart.
internal suspend fun prepareWebCookies(vault: Vault, environment: String) {
    val key = "dsh:webCookieEnvironment"
    if (withContext(Dispatchers.IO) { vault.get(key) } == environment) return
    val cookies = CookieManager.getInstance()
    kotlinx.coroutines.suspendCancellableCoroutine<Unit> { done ->
        cookies.removeAllCookies { done.resumeWith(Result.success(Unit)) }
    }
    cookies.flush()
    withContext(Dispatchers.IO) { vault.put(key, environment) }
}

@Composable
internal fun DshWebShell(vm: DshViewModel, app: AppViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val env by app.environment.state.collectAsStateWithLifecycle()
    var settings by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val origin = state.webOrigin
    val showSettings = settings || state.challenge != null || (!state.busy && origin == null)
    BackHandler(settings) { settings = false }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            EngineTabs("dsh", app::selectEngine, small = true)
            Spacer(Modifier.weight(1f))
            TextButton({ settings = !settings }) { Text(if (settings) "返回" else "连接") }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // Keep WebView mounted while viewing connection settings so toggling settings
            // does not destroy in-progress DSH page state; hide and disable back/focus when covered.
            if (origin != null) key(origin, reload) {
                DshBrowser(origin, visible = !showSettings) {
                    reload++
                    vm.disconnectManually()
                    vm.connect()
                }
            }
            if (showSettings) {
                Surface(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        awaitPointerEventScope { while (true) { awaitPointerEvent() } }
                    },
                    color = MaterialTheme.colorScheme.surface
                ) {
                    ConnectionScreen(env, EngineConnection(state.connected, state.busy,
                        if (state.connected) "网页通道已连接" else "网页通道未连接",
                        state.error, state.challenge, vm.environmentRevision), app.environment,
                        { settings = false; vm.connect() }, vm::disconnectManually)
                }
            }
        }
    }
}

@Suppress("SetJavaScriptEnabled")
@Composable
internal fun DshBrowser(origin: String, visible: Boolean = true, reconnect: () -> Unit) {
    var view by remember { mutableStateOf<WebView?>(null) }
    var back by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var navigation by remember { mutableIntStateOf(0) }
    var blank by remember { mutableStateOf(false) }
    LaunchedEffect(view, navigation, failure) {
        val web = view ?: return@LaunchedEffect
        if (failure != null) return@LaunchedEffect
        val page = navigation
        kotlinx.coroutines.delay(12_000)
        // A slow page may recover. Keep it mounted and never replay a request automatically.
        while (true) {
            web.evaluateJavascript("Boolean(document.documentElement && document.body && " +
                "document.documentElement.getBoundingClientRect().height > 0 && " +
                "document.body.getBoundingClientRect().height > 0 && " +
                "(document.body.innerText.trim() || " +
                "document.querySelector('input,button,textarea,[contenteditable=true]')))") { result ->
                if (page == navigation && view === web) blank = result == "false"
            }
            kotlinx.coroutines.delay(2_000)
            if (!blank) break
        }
    }
    var files by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloadFile by remember { mutableStateOf<java.io.File?>(null) }
    var downloadNotice by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { result ->
        files?.onReceiveValue(result.takeIf { it.isNotEmpty() }?.toTypedArray())
        files = null
    }
    val saveDownload = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val local = downloadFile
        downloadFile = null
        if (uri == null || local == null || !local.exists()) {
            local?.delete()
            downloading = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                val ok = try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out ->
                            local.inputStream().use { it.copyTo(out, 65536) }
                        }
                    }
                    true
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                downloadNotice = if (ok) "文件已保存" else "保存失败"
            } finally {
                local.delete()
                downloading = false
            }
        }
    }
    BackHandler(back && visible) { view?.goBack() }
    DisposableEffect(Unit) {
        onDispose {
            files?.onReceiveValue(null)
            files = null
            downloadFile?.delete()
            downloadFile = null
            downloading = false
            view = null
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (failure != null || blank) {
            Text(failure ?: "网页暂时没有显示内容。可以继续等待，或重新加载。", Modifier.padding(16.dp))
            TextButton(reconnect) { Text("重新加载") }
            if (failure != null) return@Column
        }
        downloadNotice?.let { notice ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton({ downloadNotice = null }) { Text("关闭") }
            }
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            update = { web ->
                web.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
                if (!visible) web.clearFocus()
            },
            onRelease = { it.destroy() },
            factory = { context ->
        WebView(context).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )
            view = this
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (!url.startsWith("$origin/") || downloading) return@setDownloadListener
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                downloading = true
                scope.launch {
                    downloadNotice = "正在下载 $name…"
                    var temp: java.io.File? = null
                    try {
                        temp = withContext(Dispatchers.IO) {
                            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                            conn.instanceFollowRedirects = false
                            conn.connectTimeout = 15_000
                            conn.readTimeout = 45_000
                            CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                            if (userAgent.isNotBlank()) conn.setRequestProperty("User-Agent", userAgent)
                            try {
                                check(conn.responseCode in 200..299) { "下载失败 (${conn.responseCode})" }
                                val f = java.io.File.createTempFile("pockethelm-dsh-", ".tmp", context.cacheDir)
                                try {
                                    conn.inputStream.use { input ->
                                        f.outputStream().use { out ->
                                            val buf = ByteArray(32768)
                                            var total = 0L
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val n = input.read(buf)
                                                if (n < 0) break
                                                total += n
                                                check(total <= RemoteFile.MAX_FILE) { "文件超过 20 MiB" }
                                                out.write(buf, 0, n)
                                            }
                                        }
                                    }
                                    f
                                } catch (e: Throwable) { f.delete(); throw e }
                            } finally { conn.disconnect() }
                        }
                        downloadFile?.delete()
                        downloadFile = temp
                        downloadNotice = null
                        saveDownload.launch(name)
                    } catch (e: CancellationException) {
                        temp?.delete()
                        if (downloadFile === temp) downloadFile = null
                        downloading = false
                        throw e
                    } catch (e: Exception) {
                        temp?.delete()
                        if (downloadFile === temp) downloadFile = null
                        downloading = false
                        downloadNotice = e.message ?: "下载失败"
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(web: WebView, callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams): Boolean {
                    if (files != null) return false
                    files = callback
                    val launched = runCatching { picker.launch(arrayOf("*/*")) }.isSuccess
                    if (!launched) {
                        files = null
                        callback.onReceiveValue(null)
                        return false
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(web: WebView, url: String, icon: android.graphics.Bitmap?) {
                    navigation++
                    blank = false
                }
                override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
                    failure = "网页进程已停止，请重新加载。"
                    view = null
                    return true
                }
                override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest) =
                    !request.url.toString().startsWith("$origin/")
                override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (uri.scheme in listOf("http", "https") && !uri.toString().startsWith("$origin/"))
                        return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
                    return null
                }
                override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) failure = "无法打开 DeepSeek 网页，请检查开发机上的网页服务和代理。"
                }
                override fun onPageFinished(web: WebView, url: String) {
                    back = web.canGoBack()
                    CookieManager.getInstance().flush()
                }
            }
            if (installDshCompatibility(origin)) loadUrl("$origin/")
            else failure = "系统 WebView 版本过低，请更新 Android System WebView 后重试。"
        }
    })
    }
}
