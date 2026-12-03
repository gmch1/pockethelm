package com.gmch.codexremote

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.*
import org.commonmark.node.Text as MdText
import org.commonmark.node.Paragraph as MdParagraph
import org.commonmark.parser.Parser
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import java.net.URI

internal data class MarkdownRun(val text: String, val bold: Boolean = false, val italic: Boolean = false,
    val code: Boolean = false, val strike: Boolean = false, val link: String? = null)
internal data class MarkdownBlock(val kind: String, val runs: List<MarkdownRun> = emptyList(),
    val depth: Int = 0, val marker: String = "", val heading: Int = 0, val quoted: Boolean = false,
    val code: String = "", val language: String = "", val rows: List<List<List<MarkdownRun>>> = emptyList())

internal fun safeMarkdownLink(destination: String): String? = runCatching {
    val uri = URI(destination)
    destination.takeIf { uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() }
}.getOrNull()

private val markdownParser = Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
private fun Node.children(): List<Node> = buildList { var child = firstChild; while (child != null) { add(child); child = child.next } }
private fun inlineMarkdown(node: Node, style: MarkdownRun = MarkdownRun("")): List<MarkdownRun> = buildList {
    node.children().forEach { child ->
        when (child) {
            is MdText -> add(style.copy(text = child.literal))
            is Code -> add(style.copy(text = child.literal, code = true))
            is StrongEmphasis -> addAll(inlineMarkdown(child, style.copy(bold = true)))
            is Emphasis -> addAll(inlineMarkdown(child, style.copy(italic = true)))
            is Strikethrough -> addAll(inlineMarkdown(child, style.copy(strike = true)))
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

internal fun parseMarkdown(source: String): List<MarkdownBlock> {
    val text = source.take(24_000)
    return try {
        val result = mutableListOf<MarkdownBlock>()
        fun walk(node: Node, depth: Int = 0, quoted: Boolean = false, marker: String = "") {
            when (node) {
                is MdParagraph -> result += MarkdownBlock("text", inlineMarkdown(node), depth, marker, quoted = quoted)
                is Heading -> result += MarkdownBlock("text", inlineMarkdown(node), depth, marker, node.level, quoted)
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
                    fun collect(n: Node) { if (n is TableRow) rows += n.children().map(::inlineMarkdown) else n.children().forEach(::collect) }
                    collect(node)
                    require(rows.sumOf { it.size } <= 512 && rows.all { it.size <= 12 })
                    result += MarkdownBlock("table", depth = depth, rows = rows)
                }
                else -> node.children().forEach { walk(it, depth, quoted, marker) }
            }
        }
        walk(markdownParser.parse(text)); require(result.size <= 512); result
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

/** Native Compose text: selectable, no remote image fetch, no HTML/JS execution. */
@Composable
internal fun MarkdownText(source: String) {
    val parsed by produceState<Pair<String, List<MarkdownBlock>>?>(null, source) {
        value = withContext(Dispatchers.Default) { source to parseMarkdown(source) }
    }
    val blocks = parsed?.takeIf { it.first == source }?.second
        ?: listOf(MarkdownBlock("text", listOf(MarkdownRun(source))))
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            val indent = Modifier.fillMaxWidth().padding(start = (block.depth.coerceAtMost(8) * 12).dp)
            when (block.kind) {
                "rule" -> HorizontalDivider(indent)
                "code" -> Surface(indent, color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                    Column(Modifier.padding(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(block.language.ifBlank { "代码" }, fontSize = 10.sp)
                            TextButton({ clipboard.setText(AnnotatedString(block.code)) }, contentPadding = PaddingValues(0.dp)) { Text("复制代码", fontSize = 11.sp) }
                        }
                        Text(block.code, Modifier.horizontalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp, lineHeight = 18.sp, softWrap = false)
                    }
                }
                "table" -> Column(indent.horizontalScroll(rememberScrollState())) {
                    block.rows.forEachIndexed { index, cells -> Row {
                        cells.forEach { runs -> Box(Modifier.width(160.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(8.dp)) {
                            Text(markdownInline(runs, index == 0), fontSize = 13.sp, lineHeight = 20.sp)
                        } }
                    } }
                }
                else -> Row(indent.then(if (block.quoted) Modifier.background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp) else Modifier)) {
                    if (block.marker.isNotBlank()) Text(block.marker, Modifier.padding(end = 8.dp), fontSize = 14.sp)
                    Text(markdownInline(block.runs), Modifier.weight(1f),
                        fontSize = when (block.heading) { 1 -> 22.sp; 2 -> 19.sp; 3 -> 17.sp; else -> 14.sp },
                        fontWeight = if (block.heading > 0) FontWeight.SemiBold else null,
                        lineHeight = if (block.heading > 0) 28.sp else 23.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}
