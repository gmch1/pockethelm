package com.gmch.codexremote

import androidx.compose.foundation.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import org.commonmark.node.*
import org.commonmark.node.Text as MdText
import org.commonmark.node.Paragraph as MdParagraph
import org.commonmark.parser.Parser
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import java.net.URI

internal data class MarkdownRun(val text: String, val bold: Boolean = false, val italic: Boolean = false,
    val code: Boolean = false, val strike: Boolean = false, val link: String? = null, val photo: String? = null, val file: String? = null)
internal data class MarkdownBlock(val kind: String, val runs: List<MarkdownRun> = emptyList(),
    val depth: Int = 0, val marker: String = "", val heading: Int = 0, val quoted: Boolean = false,
    val code: String = "", val language: String = "", val rows: List<List<List<MarkdownRun>>> = emptyList(),
    val alignments: List<TextAlign> = emptyList())

internal fun safeMarkdownLink(destination: String): String? = runCatching {
    val uri = URI(destination)
    destination.takeIf { uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() }
}.getOrNull()

private val markdownParser = Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
private fun Node.children(): List<Node> = buildList { var child = firstChild; while (child != null) { add(child); child = child.next } }
private val imageToken = Regex(
    """(?:^|(?<=[\s（(：]))(?:file:///|sandbox:/|/|~/|\./|artifacts/)[^\s()（）<>]+?\.(?:png|jpe?g|webp|gif)(?=$|[\s)），。！,])""",
    RegexOption.IGNORE_CASE
)
private val uriFileToken = Regex(
    """(?:^|(?<=[\s（(：]))(?:file:///|sandbox:/mnt/data/)[^\s()（）<>]+?(?=$|[\s)），。！,])""",
    RegexOption.IGNORE_CASE
)

private fun inlineMarkdown(node: Node, style: MarkdownRun = MarkdownRun(""),
    paths: ReplyImagePaths? = null): List<MarkdownRun> = buildList {
    node.children().forEach { child ->
        if (paths != null) {
            val destination = when (child) {
                is Link -> child.destination
                is Image -> child.destination
                is Code -> child.literal
                else -> null
            }
            val path = destination?.let(paths::resolve)
            if (path != null) {
                val label = if (child is Code) "" else inlineMarkdown(child).joinToString("") { it.text }.trim()
                add(style.copy(text = label.takeUnless { it == destination || it == path }.orEmpty(), photo = path))
                return@forEach
            }
            if (child is Image && (child.destination.startsWith('/') || child.destination.startsWith("~/") ||
                    child.destination.startsWith("file:") || child.destination.startsWith("sandbox:"))) {
                add(style.copy(text = "图片尚未导出，请让助手将图片保存到项目的 artifacts 目录并重新发送。"))
                return@forEach
            }
            val document = destination?.let(paths::document)
            if (document != null) {
                val label = if (child is Code) child.literal else inlineMarkdown(child).joinToString("") { it.text }
                add(style.copy(text = label, code = child is Code || style.code, file = document))
                return@forEach
            }
            if (child is MdText) {
                fun emitPlainWithFiles(slice: String) {
                    var pos = 0
                    for (match in uriFileToken.findAll(slice)) {
                        val doc = paths.document(match.value) ?: continue
                        if (match.range.first > pos) add(style.copy(text = slice.substring(pos, match.range.first)))
                        add(style.copy(text = match.value, file = doc))
                        pos = match.range.last + 1
                    }
                    if (pos == 0) add(style.copy(text = slice))
                    else if (pos < slice.length) add(style.copy(text = slice.substring(pos)))
                }
                var start = 0
                for (match in imageToken.findAll(child.literal)) {
                    val file = paths.resolve(match.value) ?: continue
                    if (match.range.first > start) emitPlainWithFiles(child.literal.substring(start, match.range.first))
                    add(style.copy(text = "", photo = file))
                    start = match.range.last + 1
                }
                if (start > 0) {
                    if (start < child.literal.length) emitPlainWithFiles(child.literal.substring(start))
                    return@forEach
                }
                var fileMatched = false
                for (match in uriFileToken.findAll(child.literal)) {
                    val doc = paths.document(match.value) ?: continue
                    if (match.range.first > start) add(style.copy(text = child.literal.substring(start, match.range.first)))
                    add(style.copy(text = match.value, file = doc))
                    start = match.range.last + 1
                    fileMatched = true
                }
                if (fileMatched) {
                    if (start < child.literal.length) add(style.copy(text = child.literal.substring(start)))
                    return@forEach
                }
            }
        }
        when (child) {
            is MdText -> add(style.copy(text = child.literal))
            is Code -> add(style.copy(text = child.literal, code = true))
            is StrongEmphasis -> addAll(inlineMarkdown(child, style.copy(bold = true), paths))
            is Emphasis -> addAll(inlineMarkdown(child, style.copy(italic = true), paths))
            is Strikethrough -> addAll(inlineMarkdown(child, style.copy(strike = true), paths))
            is SoftLineBreak, is HardLineBreak -> add(style.copy(text = "\n"))
            is Link -> {
                addAll(inlineMarkdown(child, style.copy(link = safeMarkdownLink(child.destination))))
                if (safeMarkdownLink(child.destination) == null && child.destination.isNotBlank())
                    add(style.copy(text = " (${child.destination})", code = true))
            }
            is Image -> {
                add(style.copy(text = "[图片] "))
                addAll(inlineMarkdown(child, style))
                add(style.copy(text = " (${child.destination})", link = safeMarkdownLink(child.destination)))
            }
            is HtmlInline -> add(style.copy(text = child.literal)) // never a WebView/HTML executor
            else -> addAll(inlineMarkdown(child, style))
        }
    }
}

internal fun parseMarkdown(source: String, paths: ReplyImagePaths? = null): List<MarkdownBlock> {
    val text = source.take(24_000)
    return try {
        val result = mutableListOf<MarkdownBlock>()
        var remainingPhotos = 8
        fun references(runs: List<MarkdownRun>, depth: Int) {
            val pathsToShow = runs.filter { it.photo != null }.distinctBy { it.photo }.take(remainingPhotos)
            val filesToShow = runs.filter { it.file != null }.distinctBy { it.file }
            if (pathsToShow.isNotEmpty()) result += MarkdownBlock("photos", pathsToShow, depth)
            if (filesToShow.isNotEmpty()) result += MarkdownBlock("files", filesToShow, depth)
            remainingPhotos -= pathsToShow.size
        }
        fun walk(node: Node, depth: Int = 0, quoted: Boolean = false, marker: String = "") {
            when (node) {
                is MdParagraph -> {
                    val runs = inlineMarkdown(node, paths = paths)
                    val photos = runs.filter { it.photo != null }.distinctBy { it.photo }
                    if (runs.any { it.text.isNotBlank() } || photos.isEmpty())
                        result += MarkdownBlock("text", runs, depth, marker, quoted = quoted)
                    val files = runs.filter { it.file != null }.distinctBy { it.file }
                    if (files.isNotEmpty()) result += MarkdownBlock("files", files, depth)
                    if (photos.isNotEmpty()) {
                        val shown = photos.take(remainingPhotos)
                        if (shown.isNotEmpty()) result += MarkdownBlock("photos", shown, depth)
                        remainingPhotos -= shown.size
                        if (shown.size < photos.size) result += MarkdownBlock("text",
                            listOf(MarkdownRun(photos.drop(shown.size).joinToString("\n") { it.photo.orEmpty() })), depth)
                    }
                }
                is Heading -> {
                    val runs = inlineMarkdown(node, paths = paths)
                    result += MarkdownBlock("text", runs, depth, marker, node.level, quoted)
                    references(runs, depth)
                }
                is FencedCodeBlock -> result += MarkdownBlock("code", depth = depth, marker = marker, quoted = quoted,
                    code = node.literal.removeSuffix("\n"), language = node.info.take(40))
                is IndentedCodeBlock -> result += MarkdownBlock("code", depth = depth, marker = marker, quoted = quoted, code = node.literal.removeSuffix("\n"))
                is HtmlBlock -> result += MarkdownBlock("text", listOf(MarkdownRun(node.literal)), depth, marker, quoted = quoted)
                is ThematicBreak -> result += MarkdownBlock("rule", depth = depth)
                is BlockQuote -> node.children().forEach { walk(it, depth + 1, true) }
                is BulletList, is OrderedList -> {
                    var number = if (node is OrderedList) node.startNumber else 0
                    node.children().forEach { item ->
                        val bullet = if (node is OrderedList) "${number++}." else "•"
                        item.children().forEachIndexed { index, child -> walk(child, depth + 1, quoted, if (index == 0) bullet else "") }
                    }
                }
                is TableBlock -> {
                    val rows = mutableListOf<List<List<MarkdownRun>>>()
                    var alignments = emptyList<TextAlign>()
                    var overflow = false
                    fun collect(n: Node) {
                        if (n !is TableRow) {
                            n.children().forEach(::collect)
                            return
                        }
                        val all = n.children().filterIsInstance<TableCell>()
                        if (all.size > 12) overflow = true
                        val cells = all.take(12)
                        if (cells.isEmpty()) return
                        if (rows.isEmpty()) {
                            alignments = cells.map { cell ->
                                when (cell.alignment) {
                                    TableCell.Alignment.CENTER -> TextAlign.Center
                                    TableCell.Alignment.RIGHT -> TextAlign.Right
                                    else -> TextAlign.Left
                                }
                            }
                        }
                        if ((rows.size + 1) * alignments.size > 512) { overflow = true; return }
                        rows += List(alignments.size) { col -> cells.getOrNull(col)?.let { inlineMarkdown(it, paths = paths) }.orEmpty() }
                    }
                    collect(node)
                    result += MarkdownBlock("table", depth = depth, rows = rows, alignments = alignments)
                    references(rows.flatten().flatten(), depth)
                    if (overflow) {
                        val raw = node.children().flatMap { it.children() }.joinToString("\n") { row ->
                            row.children().joinToString(" | ") { cell -> inlineMarkdown(cell).joinToString("") { it.text } }
                        }
                        result += MarkdownBlock("overflow", code = raw)
                    }
                }
                else -> node.children().forEach { walk(it, depth, quoted, marker) }
            }
        }
        walk(markdownParser.parse(text))
        if (result.size <= 512) result else result.take(512) + MarkdownBlock("overflow", code = text)
    } catch (_: Exception) { listOf(MarkdownBlock("text", listOf(MarkdownRun(text)))) }
}

@Composable
private fun markdownInline(runs: List<MarkdownRun>, header: Boolean = false): AnnotatedString {
    val uriHandler = LocalUriHandler.current
    val codeColor = MaterialTheme.colorScheme.surfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary
    return buildAnnotatedString {
        runs.forEach { run ->
            withStyle(SpanStyle(fontWeight = if (run.bold || header) FontWeight.SemiBold else null,
                fontStyle = if (run.italic) FontStyle.Italic else null,
                fontFamily = if (run.code) FontFamily.Monospace else null,
                background = if (run.code) codeColor else androidx.compose.ui.graphics.Color.Unspecified,
                textDecoration = if (run.strike) TextDecoration.LineThrough else null)) {
                val link = run.link
                if (link != null) withLink(LinkAnnotation.Url(link,
                    styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                    linkInteractionListener = { runCatching { uriHandler.openUri(link) } })) { append(run.text) }
                else append(run.text)
            }
        }
    }
}

/** A shared grid for all rows. A cell with wrapped text sets the entire row height. */
@Composable
private fun MarkdownTable(block: MarkdownBlock, modifier: Modifier) {
    val columns = block.alignments.size
    if (columns == 0) return
    val colors = MaterialTheme.colorScheme
    val line = colors.outlineVariant
    val shape = MaterialTheme.shapes.small
    // Measure only the header. A partially received row must not resize every
    // other row or reset the horizontal scroll position of a wide table.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val header = block.rows.first()
    val style = LocalTextStyle.current.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    val weights = remember(header, measurer, style, density) {
        val twoEm = with(density) { 13.sp.toPx() * 2 }
        header.map { runs ->
            val label = runs.joinToString("") { it.text }
            val width = measurer.measure(label, style, softWrap = false, maxLines = 1).size.width
            (width / twoEm).coerceIn(1f, 2f)
        }
    }
    val totalWeight = weights.sum()
    val minWidth = with(density) { maxOf(80.dp, 60.sp.toDp() + 18.dp) }
    BoxWithConstraints(modifier) {
        val gridWidth = maxOf(maxWidth, minWidth * totalWeight)
        Surface(Modifier.fillMaxWidth(), shape = shape, border = BorderStroke(1.dp, line), color = colors.surface) {
            Column(Modifier.horizontalScroll(rememberScrollState())) {
                block.rows.forEachIndexed { index, cells ->
                    if (index > 0) HorizontalDivider(Modifier.width(gridWidth), color = line)
                    Row(Modifier.width(gridWidth)
                        .then(if (index == 0) Modifier.background(colors.surfaceContainerHigh) else Modifier)
                        .drawBehind {
                            var used = 0f
                            for (i in 0 until columns - 1) {
                                used += weights[i]
                                val x = size.width * used / totalWeight
                                drawLine(line, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                            }
                        }) {
                        cells.forEachIndexed { col, runs ->
                            Text(markdownInline(runs, index == 0), Modifier.weight(weights[col]).padding(9.dp),
                                textAlign = block.alignments[col], fontSize = 13.sp, lineHeight = 20.sp,
                                color = colors.onSurface)
                        }
                    }
                }
            }
        }
    }
}

/** Native Compose text: selectable, no remote image fetch, no HTML/JS execution. */
@Composable
internal fun MarkdownText(source: String, messageId: String = "", replyPhotos: ReplyPhotos? = null) {
    // Do not replace the formatted content with raw markup between deltas. One
    // parser per visible message consumes the newest pending input after each pass.
    val currentSource by rememberUpdatedState(source)
    val paths = replyPhotos?.paths
    val blocks by produceState(emptyList<MarkdownBlock>(), messageId, paths) {
        snapshotFlow { currentSource }.conflate().collect { text ->
            value = withContext(Dispatchers.Default) { parseMarkdown(text, paths) }
        }
    }
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            val indent = Modifier.fillMaxWidth().padding(start = (block.depth.coerceAtMost(8) * 12).dp)
            when (block.kind) {
                "rule" -> HorizontalDivider(indent)
                "code" -> Surface(indent, color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                    var wrap by remember(block.language) { mutableStateOf(false) }
                    Column(Modifier.padding(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(block.language.ifBlank { "代码" }, Modifier.weight(1f), fontSize = 12.sp)
                            TextButton({ wrap = !wrap }) { Text(if (wrap) "横向滚动" else "换行", fontSize = 12.sp) }
                            TextButton({ clipboard.setText(AnnotatedString(block.code)) }, contentPadding = PaddingValues(0.dp)) { Text("复制代码", fontSize = 11.sp) }
                        }
                        SelectionContainer {
                            Text(block.code, if (wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()),
                                fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, softWrap = wrap)
                        }
                    }
                }
                "photos" -> if (replyPhotos != null) Box(indent) {
                    PhotoGallery(block.runs.mapNotNull { it.photo }, messageId, replyPhotos.viewer, reply = true)
                }
                "files" -> block.runs.forEach { it.file?.let { file -> FileCard(file) } }
                "overflow" -> {
                    var open by remember { mutableStateOf(false) }
                    TextButton({ open = true }) { Text("内容较长，查看完整文本") }
                    if (open) TextReader(block.code, "完整文本") { open = false }
                }
                "table" -> MarkdownTable(block, indent)
                else -> Row(indent.then(if (block.quoted) Modifier.background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp) else Modifier)) {
                    if (block.marker.isNotBlank()) Text(block.marker, Modifier.padding(end = 8.dp), fontSize = 14.sp)
                    Text(markdownInline(block.runs), Modifier.weight(1f),
                        fontSize = when (block.heading) { 1 -> 22.sp; 2 -> 19.sp; 3 -> 18.sp; else -> 16.sp },
                        fontWeight = if (block.heading > 0) FontWeight.SemiBold else null,
                        lineHeight = if (block.heading > 0) 28.sp else 26.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}
