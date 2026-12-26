package com.gmch.codexremote

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal typealias PhotoLoader = suspend (clientId: String, index: Int, id: String, side: Int) -> ByteArray?

internal data class ReplyPhotos(val paths: ReplyImagePaths, val viewer: PhotoViewer)

/** A bounded cache of images for the current environment, never part of saved UI state. */
internal class PhotoCache {
    private val originals = object : LruCache<String, ByteArray>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val submissions = LruCache<String, List<String>>(128)
    private val reads = Semaphore(2)
    private class Flight(val data: Deferred<ByteArray?>, var users: Int = 0)
    private val pending = mutableMapOf<String, Flight>()

    fun remember(clientId: String, attachments: List<ChatAttachment>) {
        if (attachments.isEmpty()) return
        submissions.put(clientId, attachments.map { it.id })
        attachments.forEach { originals.put(it.id, it.data) }
    }

    suspend fun load(clientId: String, index: Int, id: String, side: Int, fetch: suspend (String) -> ByteArray?): ByteArray? {
        val key = id.ifEmpty { submissions.get(clientId)?.getOrNull(index).orEmpty() }
        if (key.isBlank()) return null
        originals.get(key)?.let { return it }
        if (!ImagePolicy.isUploadId(key)) return null
        return read("attachment:$side:$key") { fetch(key) }
    }

    fun cancelPending() {
        val stale = synchronized(pending) { pending.values.toList().also { pending.clear() } }
        stale.forEach { it.data.cancel() }
    }

    suspend fun read(key: String, fetch: suspend () -> ByteArray?): ByteArray? {
        originals.get(key)?.let { return it }
        val context = currentCoroutineContext()
        val flight = synchronized(pending) {
            pending.getOrPut(key) {
                // A second tile may still need the result after the first tile disappears.
                val worker = CoroutineScope(context.minusKey(Job))
                Flight(worker.async(start = CoroutineStart.LAZY) {
                    reads.withPermit {
                        originals.get(key) ?: fetch()?.also {
                            ensureActive()
                            originals.put(key, it)
                        }
                    }
                })
            }.also { it.users++ }
        }
        try {
            return flight.data.await()
        } finally {
            synchronized(pending) {
                if (--flight.users == 0) {
                    if (pending[key] === flight) pending.remove(key)
                    flight.data.cancel()
                }
            }
        }
    }
}

private val decodeSlots = Semaphore(2)

private suspend fun decodePhoto(bytes: ByteArray, limit: Int): ImageBitmap? = decodeSlots.withPermit {
    withContext(Dispatchers.Default) {
        if (bytes.isEmpty() || bytes.size > ImagePolicy.OUTPUT_MAX_BYTES) return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType !in ImagePolicy.ALLOWED_SOURCE_MIME ||
            ImagePolicy.checkSource(bounds.outWidth, bounds.outHeight, bytes.size.toLong()) != null)
            return@withContext null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImagePolicy.sampleSize(bounds.outWidth, bounds.outHeight, limit)
            val pixelLimit = if (limit >= 1600) 6_000_000L else 1_000_000L
            while ((bounds.outWidth / inSampleSize).toLong() * (bounds.outHeight / inSampleSize) > pixelLimit)
                inSampleSize *= 2
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }
}

/** Keep the preview outside the lazy row. An ACK or a new reply may dispose that row. */
internal class PhotoViewer(val load: PhotoLoader, private val canRequestOriginal: Boolean) {
    private data class Preview(val ids: List<String>, val clientId: String, val index: Int)
    private var preview by mutableStateOf<Preview?>(null)

    fun open(ids: List<String>, clientId: String, index: Int) {
        if (index in ids.indices) preview = Preview(ids, clientId, index)
    }

    @Composable
    fun PreviewDialog() {
        val (ids, clientId, opened) = preview ?: return
        val close = { preview = null }
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var pendingSave by remember { mutableStateOf<ByteArray?>(null) }
        var saveHint by remember(opened) { mutableStateOf<String?>(null) }
        var original by remember(opened) { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val bytes = pendingSave
            pendingSave = null
            if (uri == null || bytes == null) {
                saving = false
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                try {
                    val ok = try {
                        withContext(Dispatchers.IO) {
                            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                        }
                        true
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                    saveHint = if (ok) "图片已保存" else "保存失败"
                } finally {
                    saving = false
                }
            }
        }
        Dialog(onDismissRequest = close,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
                key(opened, original) {
                    PhotoTile(ids[opened], clientId, opened, load, Modifier.fillMaxSize(), full = true, original = original,
                        onOpen = close)
                }
                Row(Modifier.align(Alignment.TopEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canRequestOriginal) {
                        TextButton({ original = !original },
                            modifier = Modifier.background(Color.Black.copy(alpha = .55f), CircleShape)) {
                            Text(if (original) "返回预览" else "查看原图", color = Color.White)
                        }
                    }
                    IconButton({
                        if (saving) return@IconButton
                        saving = true
                        val targetIndex = opened
                        val targetId = ids[targetIndex]
                        scope.launch {
                            saveHint = "正在准备保存…"
                            val bytes = try {
                                load(clientId, targetIndex, targetId, 0)
                            } catch (e: CancellationException) {
                                saving = false
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (bytes == null || preview?.index != targetIndex) {
                                saving = false
                                if (preview?.index == targetIndex) saveHint = "图片暂不可用"
                            } else {
                                pendingSave = bytes
                                val base = targetId.substringAfterLast('/').ifBlank { "image-${targetIndex + 1}.png" }
                                val name = if ('.' in base) base else "$base.jpg"
                                saveHint = null
                                runCatching { saveLauncher.launch(name) }.onFailure {
                                    pendingSave = null
                                    saving = false
                                    saveHint = "无法打开系统保存界面"
                                }
                            }
                        }
                    }, Modifier.background(Color.Black.copy(alpha = .55f), CircleShape), enabled = !saving) {
                        Icon(Icons.Outlined.Download, "保存图片", tint = Color.White)
                    }
                    IconButton(close, Modifier.background(Color.Black.copy(alpha = .55f), CircleShape)) {
                        Icon(Icons.Outlined.Close, "关闭预览", tint = Color.White)
                    }
                }
                saveHint?.let { hint ->
                    Surface(Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
                        color = Color.Black.copy(alpha = .75f), shape = CircleShape) {
                        Text(hint, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Color.White, fontSize = 12.sp)
                    }
                }
                if (ids.size > 1) Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                    .background(Color.Black.copy(alpha = .65f), CircleShape), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ open(ids, clientId, opened - 1) }, enabled = opened > 0) {
                        Icon(Icons.Outlined.ChevronLeft, "上一张", tint = if (opened > 0) Color.White else Color.Gray)
                    }
                    Text("${opened + 1} / ${ids.size}", color = Color.White)
                    IconButton({ open(ids, clientId, opened + 1) }, enabled = opened < ids.lastIndex) {
                        Icon(Icons.Outlined.ChevronRight, "下一张", tint = if (opened < ids.lastIndex) Color.White else Color.Gray)
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberPhotoViewer(load: PhotoLoader, canRequestOriginal: Boolean = false): PhotoViewer {
    val viewer = remember(load, canRequestOriginal) { PhotoViewer(load, canRequestOriginal) }
    viewer.PreviewDialog()
    return viewer
}

/** One gallery for the editor and the timeline. The editor owns removal, the timeline is read-only. */
@Composable
internal fun PhotoGallery(
    ids: List<String>, clientId: String, viewer: PhotoViewer, remove: ((String) -> Unit)? = null,
    editable: Boolean = false, reply: Boolean = false
) {
    if (ids.isEmpty()) return
    val load = viewer.load
    if (remove != null) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ids.forEachIndexed { index, id ->
                key(id) {
                    Box(Modifier.size(86.dp)) {
                        PhotoTile(id, clientId, index, load, Modifier.size(78.dp).align(Alignment.BottomStart),
                            onOpen = { viewer.open(ids, clientId, index) })
                        IconButton({ remove(id) }, enabled = editable,
                            modifier = Modifier.align(Alignment.TopEnd).size(36.dp)) {
                            Icon(Icons.Outlined.Close, "移除图片", Modifier.size(25.dp)
                                .background(Color.Black.copy(alpha = .72f), CircleShape).padding(4.dp),
                                tint = Color.White)
                        }
                    }
                }
            }
        }
    } else {
        Column(if (reply) Modifier.fillMaxWidth() else Modifier.width(if (ids.size == 1) 212.dp else 230.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ids.indices.take(ImagePolicy.MESSAGE_MAX).chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    pair.forEach { index ->
                        PhotoTile(ids[index], clientId, index, load, Modifier.weight(1f),
                            sent = true, reply = reply, single = ids.size == 1, onOpen = { viewer.open(ids, clientId, index) })
                    }
                    if (pair.size == 1 && ids.size > 1) Spacer(Modifier.weight(1f))
                }
            }
            if (ids.size > ImagePolicy.MESSAGE_MAX) {
                TextButton({ viewer.open(ids, clientId, ImagePolicy.MESSAGE_MAX) }, Modifier.align(Alignment.CenterHorizontally)) {
                    Text("查看其余 ${ids.size - ImagePolicy.MESSAGE_MAX} 张")
                }
            }
        }
    }
}

@Composable
private fun PhotoTile(id: String, clientId: String, index: Int, load: PhotoLoader, modifier: Modifier,
    full: Boolean = false, original: Boolean = false, sent: Boolean = false, reply: Boolean = false, single: Boolean = false, onOpen: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(id, clientId, index, load) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(id, clientId, index, load) { mutableStateOf(true) }
    LaunchedEffect(id, clientId, index, load, attempt, full, single) {
        loading = true
        try {
            // Let quick flings dispose the tile before any remote work starts.
            if (!full && !sent) delay(120)
            val side = if (original) 0 else if (full) 1600 else if (single) 768 else 384
            bitmap = load(clientId, index, id, side)?.let { decodePhoto(it, if (original) 2048 else side) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { bitmap = null }
        finally { loading = false }
    }
    val image = bitmap
    val colors = MaterialTheme.colorScheme
    val aspect = if (single && image != null) {
        val ratio = image.width.toFloat() / image.height
        if (reply) ratio.coerceIn(.55f, 2.4f) else ratio.coerceIn(.85f, 1.85f)
    } else 1f
    val tile = if (full) modifier else {
        val bounds = if (single && image == null && !loading) modifier.height(80.dp) else modifier.aspectRatio(aspect)
        bounds.clip(RoundedCornerShape(14.dp)).background(colors.surfaceVariant)
    }
    Box(tile, contentAlignment = Alignment.Center) {
        when {
            loading -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            image == null -> Column(Modifier.fillMaxSize()
                .clickable(enabled = id.isNotEmpty(), onClickLabel = "重试加载图片") { attempt++ }.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(Icons.Outlined.BrokenImage, null, tint = if (full) Color.Gray else colors.onSurfaceVariant)
                Text(if (id.isEmpty()) "图片不可用" else "图片不可用 · 点按重试",
                    fontSize = 11.sp, color = if (full) Color.White else colors.onSurfaceVariant)
            }
            full -> {
                var scale by remember { mutableFloatStateOf(1f) }
                var offset by remember { mutableStateOf(Offset.Zero) }
                Image(image, "图片预览 ${index + 1}", Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onOpen() }, onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            offset = Offset.Zero
                        })
                    }.pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 5f)
                            val dx = size.width * (scale - 1) / 2
                            val dy = size.height * (scale - 1) / 2
                            offset = Offset((offset.x + pan.x).coerceIn(-dx, dx), (offset.y + pan.y).coerceIn(-dy, dy))
                        }
                    }.graphicsLayer {
                        scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                    }, contentScale = ContentScale.Fit)
            }
            else -> Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "查看大图", onClick = onOpen)) {
                Image(image, "查看图片 ${index + 1}", Modifier.fillMaxSize(),
                    contentScale = if (reply) ContentScale.Fit else ContentScale.Crop,
                    alignment = if (!reply && image.height > image.width * 1.5) Alignment.TopCenter else Alignment.Center)
                if (sent) Icon(Icons.Outlined.ZoomIn, null, Modifier.align(Alignment.BottomEnd).padding(6.dp)
                    .size(26.dp).background(Color.Black.copy(alpha = .5f), CircleShape).padding(4.dp), tint = Color.White)
            }
        }
    }
}
