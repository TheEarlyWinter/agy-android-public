package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.pow

// Magazine markdown: parsed off the main thread into immutable blocks and
// rendered borderless on the page (the reference's no-box typography).
// Parsing is cached by (messageId, textLength) so scrolling never re-parses.

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val spans: List<InlineSpan>) : MarkdownBlock
    data class Paragraph(val spans: List<InlineSpan>) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class BulletList(val items: List<List<InlineSpan>>) : MarkdownBlock
    data class OrderedList(val items: List<List<InlineSpan>>, val start: Int = 1) : MarkdownBlock
    data class Quote(val spans: List<InlineSpan>) : MarkdownBlock
    data class Table(val headers: List<List<InlineSpan>>, val rows: List<List<List<InlineSpan>>>) : MarkdownBlock
    data object Rule : MarkdownBlock

    /** F9: a display formula. [latex] is the source between the fences. */
    data class MathBlock(val latex: String) : MarkdownBlock
}

data class InlineSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
    /** F9: [text] is LaTeX math source, rendered as a formula not prose. */
    val math: Boolean = false
)

object MarkdownParser {

    fun parse(text: String): List<MarkdownBlock> {
        if (text.isEmpty()) return emptyList()
        val lines = text.replace("\r\n", "\n").split("\n")
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0
        val paragraph = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraph.isEmpty()) return
            val joined = paragraph.joinToString(" ").trim()
            paragraph.clear()
            if (joined.isNotEmpty()) blocks += MarkdownBlock.Paragraph(parseInline(joined))
        }

        fun isRule(line: String): Boolean {
            val t = line.trim().replace(" ", "").replace("\t", "")
            return t.length >= 3 && (t.all { it == '-' } || t.all { it == '*' } || t.all { it == '_' })
        }

        fun tableCells(line: String): List<String> {
            var t = line.trim()
            if (t.startsWith("|")) t = t.drop(1)
            if (t.endsWith("|")) t = t.dropLast(1)
            return t.split("|").map { it.trim() }
        }

        fun isTableSeparator(line: String): Boolean {
            val cells = tableCells(line)
            return cells.isNotEmpty() && cells.all { cell ->
                val c = cell.replace("-", "").replace(":", "").trim()
                c.isEmpty() && cell.contains("-")
            }
        }

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // Fenced code (an unclosed fence runs to the end, for streaming).
            if (trimmed.startsWith("```")) {
                flushParagraph()
                val language = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    if (code.isNotEmpty()) code.append("\n")
                    code.append(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks += MarkdownBlock.CodeBlock(language, code.toString())
                continue
            }

            // F9: display math — $$...$$ or \[...\]. Fences are detected
            // before any paragraph can eat the dollars; an unclosed fence
            // is not a block, so a half-streamed formula stays plain text.
            if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) {
                val scan = MathParser.scanMathBlock(lines, i)
                if (scan != null) {
                    flushParagraph()
                    blocks += MarkdownBlock.MathBlock(scan.latex)
                    i = scan.nextLine
                    val trailing = scan.trailing
                    if (!trailing.isNullOrEmpty()) paragraph += trailing
                    continue
                }
            }

            // Table: header row followed by a --- separator row.
            if (trimmed.contains("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
                flushParagraph()
                val headers = tableCells(line).map { parseInline(it) }
                i += 2
                val rows = mutableListOf<List<List<InlineSpan>>>()
                while (i < lines.size && lines[i].trim().isNotEmpty() && lines[i].contains("|")) {
                    rows += tableCells(lines[i]).map { parseInline(it) }
                    i++
                }
                blocks += MarkdownBlock.Table(headers, rows)
                continue
            }

            // Heading.
            val headingMatch = Regex("^(#{1,6})\\s+(.*)$").find(trimmed)
            if (headingMatch != null) {
                flushParagraph()
                blocks += MarkdownBlock.Heading(
                    headingMatch.groupValues[1].length,
                    parseInline(headingMatch.groupValues[2].trim())
                )
                i++
                continue
            }

            if (isRule(trimmed)) {
                flushParagraph()
                blocks += MarkdownBlock.Rule
                i++
                continue
            }

            // Blockquote: consecutive > lines merge into one quote.
            if (trimmed.startsWith(">")) {
                flushParagraph()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines += lines[i].trim().removePrefix(">").trim()
                    i++
                }
                blocks += MarkdownBlock.Quote(parseInline(quoteLines.joinToString(" ")))
                continue
            }

            // Lists: consecutive items of one kind merge into one block.
            val bulletMatch = Regex("^[-*+]\\s+(.*)$").find(trimmed)
            val orderedMatch = Regex("^(\\d+)[.)]\\s+(.*)$").find(trimmed)
            if (bulletMatch != null || orderedMatch != null) {
                flushParagraph()
                val ordered = orderedMatch != null
                val startNumber = orderedMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val items = mutableListOf<List<InlineSpan>>()
                while (i < lines.size) {
                    val itemLine = lines[i].trim()
                    val itemMatch = if (ordered) {
                        Regex("^(\\d+)[.)]\\s+(.*)$").find(itemLine)
                    } else {
                        Regex("^[-*+]\\s+(.*)$").find(itemLine)
                    } ?: break
                    val contentGroup = if (ordered) 2 else 1
                    items += parseInline(itemMatch.groupValues[contentGroup].trim())
                    i++
                }
                blocks += if (ordered) {
                    MarkdownBlock.OrderedList(items, start = startNumber)
                } else {
                    MarkdownBlock.BulletList(items)
                }
                continue
            }

            if (trimmed.isEmpty()) {
                flushParagraph()
                i++
                continue
            }

            paragraph += trimmed
            i++
        }
        flushParagraph()
        return blocks
    }

    fun parseInline(text: String): List<InlineSpan> {
        val spans = mutableListOf<InlineSpan>()
        var plain = StringBuilder()
        var i = 0

        fun flushPlain() {
            if (plain.isNotEmpty()) {
                spans += InlineSpan(plain.toString())
                plain = StringBuilder()
            }
        }

        // Underscore emphasis needs word boundaries (A22): intraword
        // underscores in identifiers (my_project_file) stay literal,
        // while spaced _italic_ / __bold__ still parse. Asterisks keep
        // the permissive behavior (CommonMark allows intraword *).
        fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'
        fun underscoreOpensAt(pos: Int): Boolean =
            pos == 0 || !isWordChar(text[pos - 1])
        fun findUnderscoreCloser(marker: String, from: Int): Int {
            var idx = text.indexOf(marker, from)
            while (idx >= 0) {
                val after = idx + marker.length
                if (after >= text.length || !isWordChar(text[after])) return idx
                idx = text.indexOf(marker, idx + 1)
            }
            return -1
        }

        while (i < text.length) {
            when {
                text.startsWith("`", i) -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i) {
                        flushPlain()
                        spans += InlineSpan(text.substring(i + 1, end), code = true)
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text.startsWith("**", i) ||
                    (text.startsWith("__", i) && underscoreOpensAt(i)) -> {
                    val marker = text.substring(i, i + 2)
                    val end = if (marker == "__") {
                        findUnderscoreCloser(marker, i + 2)
                    } else {
                        text.indexOf(marker, i + 2)
                    }
                    if (end > i + 2) {
                        flushPlain()
                        spans += parseInline(text.substring(i + 2, end)).map { it.copy(bold = true) }
                        i = end + 2
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '*' || (text[i] == '_' && underscoreOpensAt(i)) -> {
                    val marker = text[i]
                    val end = if (marker == '_') {
                        findUnderscoreCloser("_", i + 1)
                    } else {
                        text.indexOf(marker, i + 1)
                    }
                    if (end > i + 1) {
                        flushPlain()
                        spans += parseInline(text.substring(i + 1, end)).map { it.copy(italic = true) }
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '[' -> {
                    val close = text.indexOf(']', i + 1)
                    if (close > i && close + 1 < text.length && text[close + 1] == '(') {
                        val endParen = text.indexOf(')', close + 2)
                        if (endParen > close + 2) {
                            flushPlain()
                            val label = text.substring(i + 1, close)
                            val url = text.substring(close + 2, endParen).trim()
                            spans += InlineSpan(label, link = url)
                            i = endParen + 1
                        } else {
                            plain.append(text[i]); i++
                        }
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                // F1: a bare http(s) URL outside a code span is a link too.
                // The run stops at the first non-ASCII character, so Chinese
                // prose glued to the URL is never swallowed; trailing
                // sentence punctuation is trimmed by the pure helper.
                text.startsWith("http://", i, ignoreCase = true) ||
                    text.startsWith("https://", i, ignoreCase = true) -> {
                    val url = bareLinkAt(text, i)
                    if (url.isNotEmpty()) {
                        flushPlain()
                        spans += InlineSpan(url, link = url)
                        i += url.length
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                // F9: inline math. A code span already consumed its dollars
                // above; here the currency guards in MathParser decide
                // whether two dollars are a formula or a price.
                text.startsWith("$$", i) -> {
                    val match = MathParser.inlineDoubleDollarAt(text, i)
                    if (match != null) {
                        flushPlain()
                        spans += InlineSpan(match.latex, math = true)
                        i = match.end
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '$' -> {
                    val match = MathParser.inlineDollarAt(text, i)
                    if (match != null) {
                        flushPlain()
                        spans += InlineSpan(match.latex, math = true)
                        i = match.end
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '\\' && i + 1 < text.length && text[i + 1] == '$' -> {
                    plain.append('$')
                    i += 2
                }
                text[i] == '\\' && i + 1 < text.length && text[i + 1] == '(' -> {
                    val match = MathParser.inlineParenAt(text, i)
                    if (match != null) {
                        flushPlain()
                        spans += InlineSpan(match.latex, math = true)
                        i = match.end
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text.startsWith("![", i) -> {
                    val close = text.indexOf(']', i + 2)
                    if (close > i) {
                        flushPlain()
                        spans += InlineSpan(text.substring(i + 2, close))
                        val after = if (close + 1 < text.length && text[close + 1] == '(') {
                            val endParen = text.indexOf(')', close + 2)
                            if (endParen > close) endParen + 1 else close + 1
                        } else {
                            close + 1
                        }
                        i = after
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                else -> {
                    plain.append(text[i]); i++
                }
            }
        }
        flushPlain()
        return spans
    }
}

/** The last closed fenced block's content, or "" — the sheet's copy action. */
fun lastCodeBlock(text: String): String {
    var last = ""
    var rest = text
    while (true) {
        val open = rest.indexOf("```")
        if (open < 0) return last
        rest = rest.substring(open + 3)
        val nl = rest.indexOf('\n')
        if (nl < 0) return last
        rest = rest.substring(nl + 1)
        val end = rest.indexOf("```")
        if (end < 0) return last
        last = rest.substring(0, end).trimEnd('\n', '\r')
        rest = rest.substring(end + 3)
    }
}

private object MarkdownCache {
    private const val MAX_ENTRIES = 64
    private val entries = object : LinkedHashMap<String, List<MarkdownBlock>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MarkdownBlock>>): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(id: String, text: String): List<MarkdownBlock>? =
        entries[cacheKey(id, text)]

    @Synchronized
    fun put(id: String, text: String, blocks: List<MarkdownBlock>) {
        entries[cacheKey(id, text)] = blocks
    }

    private fun cacheKey(id: String, text: String): String =
        "$id|${text.length}|${text.hashCode()}"
}

/**
 * What to show while a parse is in flight (audit A11), pure and
 * JVM-testable: an exact cache hit wins; a text change on the SAME
 * message keeps the previous blocks (never blank the bubble); a new
 * message starts empty rather than inheriting the previous one's body.
 */
object MarkdownDisplayPolicy {
    fun immediateBlocks(
        id: String,
        cachedForText: List<MarkdownBlock>?,
        previousId: String?,
        previousBlocks: List<MarkdownBlock>
    ): List<MarkdownBlock> = when {
        cachedForText != null -> cachedForText
        id == previousId -> previousBlocks
        else -> emptyList()
    }

    /** Streaming intermediates are shown but never cached (A11). */
    fun shouldCache(streaming: Boolean): Boolean = !streaming
}

/**
 * Parses [text] off the main thread and caches by (messageId, textLength),
 * so a scrolling transcript never re-parses on the frame thread.
 *
 * Streaming ([streaming] = true): the previous blocks stay on screen
 * while the new text parses (the old remember(id, text) reset to empty
 * on every coalesced delta — a blank flashing bubble), parses are
 * debounced 80 ms so a burst of deltas collapses into one, and
 * intermediates are not written to the LRU cache.
 */
@Composable
fun rememberMarkdownBlocks(id: String, text: String, streaming: Boolean = false): List<MarkdownBlock> {
    // Keyed by id ONLY: a text change on the same message keeps the
    // previous blocks on screen until the new parse lands (the old
    // remember(id, text) reset to empty on every delta — blank flash).
    // A different message gets its own slot and starts from its cache.
    var blocks by remember(id) {
        mutableStateOf(
            MarkdownDisplayPolicy.immediateBlocks(id, MarkdownCache.get(id, text), null, emptyList())
        )
    }
    LaunchedEffect(id, text) {
        val cached = MarkdownCache.get(id, text)
        if (cached != null) {
            blocks = cached
            return@LaunchedEffect
        }
        if (streaming) {
            // Debounce: the next delta cancels this effect before any
            // parse starts; the last delta's parse lands ~80 ms later.
            // A parse superseded mid-flight is dropped by cancellation
            // at the withContext boundary — never written over a newer one.
            kotlinx.coroutines.delay(80)
        }
        val parsed = withContext(Dispatchers.Default) {
            val fresh = MarkdownParser.parse(text)
            warmMathCaches(fresh)
            fresh
        }
        if (MarkdownDisplayPolicy.shouldCache(streaming)) {
            MarkdownCache.put(id, text, parsed)
        }
        blocks = parsed
    }
    return blocks
}

/**
 * Phase 8: warm the cache for a message that has not painted yet (a
 * history_sync increment), so the frame it lands in never parses on the
 * main thread. Safe from any thread; callers run it on Dispatchers.Default.
 */
fun warmMarkdownCache(id: String, text: String) {
    if (id.isEmpty() || text.isEmpty()) return
    if (MarkdownCache.get(id, text) != null) return
    val parsed = MarkdownParser.parse(text)
    warmMathCaches(parsed)
    MarkdownCache.put(id, text, parsed)
}

/** Test/diagnostic peek at the same cache the composables read. */
fun cachedMarkdownBlocks(id: String, text: String): List<MarkdownBlock>? =
    MarkdownCache.get(id, text)

/**
 * F1: appends [text] and, when it carries a link target, binds a
 * [LinkAnnotation] over exactly those characters. `Clickable` (rather than
 * `Url`) is what keeps `file:` and the hostile schemes away from the
 * platform: the tap lands in [onLink], which consults
 * [classifyMarkdownLink] before anything leaves the app.
 */
private fun AnnotatedString.Builder.appendLinked(
    text: String,
    link: String?,
    onLink: (String) -> Unit
) {
    val target = link?.trim()?.takeIf { it.isNotEmpty() }
    if (target == null) {
        append(text)
        return
    }
    pushLink(
        LinkAnnotation.Clickable(
            tag = target,
            styles = null,
            linkInteractionListener = object : LinkInteractionListener {
                override fun onClick(link: LinkAnnotation) {
                    onLink(target)
                }
            }
        )
    )
    append(text)
    pop()
}

/** Internal for the JVM link test: the annotation ranges are the contract. */
internal fun annotated(
    spans: List<InlineSpan>,
    palette: Palette,
    // [onLink] stays last so trailing-lambda call sites keep binding to it.
    baseSizeSp: Float = 15.5f,
    forceBold: Boolean = false,
    onLink: (String) -> Unit
) = buildAnnotatedString {
    for (span in spans) {
        if (span.math) {
            // F9: an inline formula flattened into baseline runs — serif,
            // italic variables, scripts at 0.72x with a baseline shift.
            for (run in MathCache.inline(span.text)) {
                val level = if (run.script < 0) -run.script else run.script
                val size = (baseSizeSp * 0.72f.pow(level.toFloat())).coerceAtLeast(8.5f)
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Serif,
                        fontWeight = if (run.bold || forceBold) FontWeight.SemiBold else FontWeight.Normal,
                        fontStyle = if (run.italic) FontStyle.Italic else FontStyle.Normal,
                        fontSize = size.sp,
                        baselineShift = when {
                            run.script > 0 -> BaselineShift.Superscript
                            run.script < 0 -> BaselineShift.Subscript
                            else -> null
                        },
                        color = palette.text
                    )
                )
                append(run.text)
                pop()
            }
            continue
        }
        pushStyle(
            SpanStyle(
                fontWeight = if (span.bold || forceBold) FontWeight.Bold else FontWeight.Normal,
                fontStyle = if (span.italic) FontStyle.Italic else FontStyle.Normal,
                fontFamily = if (span.code) FontFamily.Monospace else FontFamily.Default,
                fontSize = if (span.code) (baseSizeSp * 13.5f / 15.5f).sp else baseSizeSp.sp,
                color = if (span.link != null) palette.accent else palette.text,
                background = if (span.code) palette.code else Color.Unspecified,
                textDecoration = if (span.link != null) TextDecoration.Underline else TextDecoration.None
            )
        )
        appendLinked(span.text, span.link, onLink)
        pop()
    }
}

/** The plain characters of one cell, with every inline style dropped. */
internal fun inlinePlainText(spans: List<InlineSpan>): String =
    buildString { for (span in spans) append(span.text) }

// Column-width estimates for the table (v1.3.0, 10.5.1). The renderer lays
// every cell out at a fixed per-column width, so the header row, each body
// row and the hairlines between them all line up and the whole table can
// slide sideways inside the bubble without a single truncated cell.

/** One wide (CJK / fullwidth) character at the table's 13.5sp body size. */
private const val WIDE_CHAR_DP = 14

/** One narrow (latin) character: exactly half a wide one, as the fonts draw it. */
private const val NARROW_CHAR_DP = WIDE_CHAR_DP / 2

/** Room a cell spends on padding, left plus right. */
private const val CELL_HORIZONTAL_DP = 24

/**
 * True when [cp] occupies two columns in a monospaced-ish grid: CJK
 * ideographs, kana, Hangul, fullwidth forms and their compatibility blocks.
 * Everything else (latin, digits, most punctuation) counts as one.
 */
internal fun isWideCodePoint(cp: Int): Boolean = when (cp) {
    in 0x1100..0x115F -> true   // Hangul Jamo
    in 0x2E80..0x303E -> true   // CJK radicals, Kangxi, CJK symbols
    in 0x3041..0x33FF -> true   // kana, CJK compatibility
    in 0x3400..0x4DBF -> true   // CJK extension A
    in 0x4E00..0x9FFF -> true   // CJK unified ideographs
    in 0xA000..0xA4CF -> true   // Yi
    in 0xAC00..0xD7A3 -> true   // Hangul syllables
    in 0xF900..0xFAFF -> true   // CJK compatibility ideographs
    in 0xFE30..0xFE6F -> true   // CJK compatibility forms
    in 0xFF00..0xFF60 -> true   // fullwidth forms
    in 0xFFE0..0xFFE6 -> true   // fullwidth signs
    in 0x20000..0x3FFFD -> true // CJK extensions B and beyond
    else -> false
}

/** How many narrow-character cells [text] needs, widest line first. */
internal fun displayColumnUnits(text: String): Int =
    text.split('\n').maxOfOrNull { line ->
        var units = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            units += if (isWideCodePoint(cp)) 2 else 1
            i += Character.charCount(cp)
        }
        units
    } ?: 0

/**
 * One cell's estimated width in dp, padding included: one column unit is
 * [NARROW_CHAR_DP], a wide character counts as two units ([WIDE_CHAR_DP]).
 */
internal fun cellWidthDp(text: String): Int =
    displayColumnUnits(text) * NARROW_CHAR_DP + CELL_HORIZONTAL_DP

/**
 * Per-column widths for a markdown table, estimated from the plain text of
 * the header and every body row and clamped to [minDp]..[maxDp] so a one
 * character column stays tappable and a wall of prose cannot push the rest
 * of the table off into nothing.
 *
 * [rows] holds the header row first, then the body rows (the renderer feeds
 * `headers + rows`); a ragged table is measured by its widest row.
 */
internal fun tableColumnWidths(
    rows: List<List<String>>,
    minDp: Int = 72,
    maxDp: Int = 220
): List<Int> {
    if (rows.isEmpty()) return emptyList()
    val columns = rows.maxOf { it.size }
    if (columns <= 0) return emptyList()
    val widest = IntArray(columns)
    for (row in rows) {
        row.forEachIndexed { index, cell ->
            val w = cellWidthDp(cell)
            if (w > widest[index]) widest[index] = w
        }
    }
    return widest.map { it.coerceIn(minDp, maxDp) }
}

/**
 * Renders parsed blocks borderlessly. Every prose block owns its own
 * [SelectionContainer] and the two horizontally scrolling blocks (code and
 * table) put it *inside* the scroll instead of around it (v1.3.0, 10.5.1):
 * a selection container wrapped around a horizontal scroller swallows the
 * sideways drag, which is exactly what used to cut code and wide tables off.
 */
@Composable
fun MarkdownBody(blocks: List<MarkdownBlock>, palette: Palette, onCopyCode: (String) -> Unit) {
    // F1: one link handler for the whole body; the classifier decides what
    // a tap may do, so no scheme reaches the platform unchecked.
    val context = LocalContext.current
    val onLink: (String) -> Unit = remember(context) {
        { raw: String -> openMarkdownLink(context, raw) }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) Spacer(modifier = Modifier.height(10.dp))
            when (block) {
                is MarkdownBlock.Heading -> {
                    val size = when (block.level) {
                        1 -> 20.sp
                        2 -> 17.sp
                        3 -> 16.sp
                        else -> 15.5.sp
                    }
                    SelectionContainer {
                        // Headings go through annotated() like every other
                        // prose block, so inline math, italics and links in a
                        // title render instead of leaking raw LaTeX source.
                        Text(
                            text = annotated(
                                block.spans, palette,
                                baseSizeSp = size.value, forceBold = true,
                                onLink = onLink
                            ),
                            fontSize = size,
                            lineHeight = size * 1.4f,
                            color = palette.text
                        )
                    }
                }
                is MarkdownBlock.Paragraph -> SelectionContainer {
                    Text(
                        text = annotated(block.spans, palette, onLink = onLink),
                        fontSize = 15.5.sp,
                        lineHeight = 24.8.sp,
                        color = palette.text
                    )
                }
                is MarkdownBlock.MathBlock -> MathBlockView(block.latex, palette)
                is MarkdownBlock.CodeBlock -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.codeBlock)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 6.dp, top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (block.language.isNotEmpty()) {
                                Text(
                                    text = block.language,
                                    fontSize = 11.sp,
                                    color = palette.muted
                                )
                            }
                            Spacer(modifier = Modifier.weight(1f))
                            IconButton(
                                onClick = { onCopyCode(block.code) },
                                modifier = Modifier.width(28.dp).height(28.dp)
                            ) {
                                Icon(
                                    imageVector = AppIcons.Copy,
                                    contentDescription = "复制代码",
                                    tint = palette.muted,
                                    modifier = Modifier.width(15.dp).height(15.dp)
                                )
                            }
                        }
                        // Scroll OUTSIDE, selection INSIDE (10.5.1): the
                        // selection container must never wrap the scroller,
                        // or the sideways drag is read as a text selection.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                        ) {
                            SelectionContainer {
                                Text(
                                    text = block.code,
                                    fontSize = 13.sp,
                                    lineHeight = 19.5.sp,
                                    color = palette.text,
                                    fontFamily = FontFamily.Monospace,
                                    // Never wrap a long line: it slides whole.
                                    softWrap = false,
                                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                                )
                            }
                        }
                    }
                }
                is MarkdownBlock.BulletList -> SelectionContainer {
                    Column {
                        block.items.forEach { item ->
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(
                                    text = "•",
                                    fontSize = 15.5.sp,
                                    lineHeight = 24.8.sp,
                                    color = palette.muted,
                                    modifier = Modifier.width(18.dp)
                                )
                                Text(
                                    text = annotated(item, palette, onLink = onLink),
                                    fontSize = 15.5.sp,
                                    lineHeight = 24.8.sp,
                                    color = palette.text,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
                is MarkdownBlock.OrderedList -> SelectionContainer {
                    Column {
                        block.items.forEachIndexed { itemIndex, item ->
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(
                                    text = "${block.start + itemIndex}.",
                                    fontSize = 15.5.sp,
                                    lineHeight = 24.8.sp,
                                    color = palette.muted,
                                    modifier = Modifier.widthIn(min = 24.dp).padding(end = 4.dp)
                                )
                                Text(
                                    text = annotated(item, palette, onLink = onLink),
                                    fontSize = 15.5.sp,
                                    lineHeight = 24.8.sp,
                                    color = palette.text,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
                is MarkdownBlock.Quote -> SelectionContainer {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(20.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(palette.hairline)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = annotated(block.spans, palette, onLink = onLink),
                            fontSize = 15.sp,
                            lineHeight = 23.sp,
                            color = palette.secondary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MarkdownBlock.Table -> {
                    // One measurement pass over the plain text decides the
                    // per-column widths; every row (and every hairline) is
                    // laid out on that same grid inside a Column sized by
                    // its widest intrinsic child, so nothing drifts.
                    val widths = remember(block) {
                        tableColumnWidths(
                            buildList {
                                add(block.headers.map { inlinePlainText(it) })
                                block.rows.forEach { row ->
                                    add(row.map { inlinePlainText(it) })
                                }
                            }
                        )
                    }
                    // Scroll OUTSIDE, selection INSIDE (10.5.1).
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        SelectionContainer {
                            Column(modifier = Modifier.width(IntrinsicSize.Max)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(palette.subtle)
                                ) {
                                    block.headers.forEachIndexed { index, cell ->
                                        Text(
                                            text = annotated(cell, palette, onLink = onLink),
                                            fontSize = 13.5.sp,
                                            lineHeight = 19.sp,
                                            color = palette.text,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .width((widths.getOrNull(index) ?: 72).dp)
                                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                        )
                                    }
                                }
                                HairlineRow(palette)
                                block.rows.forEach { row ->
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        row.forEachIndexed { index, cell ->
                                            Text(
                                                text = annotated(cell, palette, onLink = onLink),
                                                fontSize = 13.5.sp,
                                                lineHeight = 19.sp,
                                                color = palette.text,
                                                modifier = Modifier
                                                    .width((widths.getOrNull(index) ?: 72).dp)
                                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                            )
                                        }
                                    }
                                    HairlineRow(palette)
                                }
                            }
                        }
                    }
                }
                MarkdownBlock.Rule -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(palette.hairline)
                )
            }
        }
    }
}

@Composable
private fun HairlineRow(palette: Palette) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(palette.hairline)
    )
}

/**
 * A finished or streaming reply body with native long-press text selection.
 *
 * No SelectionContainer here on purpose (v1.3.0, 10.5.1): each block owns
 * its own, so the code and table scrollers underneath it can still take a
 * sideways drag.
 */
@Composable
fun MarkdownText(
    id: String,
    text: String,
    palette: Palette,
    onCopyCode: (String) -> Unit,
    streaming: Boolean = false
) {
    val blocks = rememberMarkdownBlocks(id, text, streaming)
    MarkdownBody(blocks = blocks, palette = palette, onCopyCode = onCopyCode)
}

/**
 * F9: pre-parses every formula a block list carries (display and inline)
 * on the calling — always background — thread, so the frame that first
 * paints the message never runs the math parser. Both math maps are
 * synchronized LRUs, so a racing paint only duplicates one small parse.
 */
private fun warmMathCaches(blocks: List<MarkdownBlock>) {
    fun warmSpans(spans: List<InlineSpan>) {
        for (span in spans) {
            if (span.math) MathCache.warmInline(span.text)
        }
    }
    for (block in blocks) {
        when (block) {
            is MarkdownBlock.MathBlock -> MathCache.warmFormula(block.latex)
            is MarkdownBlock.Heading -> warmSpans(block.spans)
            is MarkdownBlock.Paragraph -> warmSpans(block.spans)
            is MarkdownBlock.BulletList -> block.items.forEach { warmSpans(it) }
            is MarkdownBlock.OrderedList -> block.items.forEach { warmSpans(it) }
            is MarkdownBlock.Quote -> warmSpans(block.spans)
            is MarkdownBlock.Table -> {
                block.headers.forEach { warmSpans(it) }
                block.rows.forEach { row -> row.forEach { warmSpans(it) } }
            }
            is MarkdownBlock.CodeBlock, MarkdownBlock.Rule -> Unit
        }
    }
}
