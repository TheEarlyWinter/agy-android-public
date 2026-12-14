package com.example.agyandroid.compose.ui

import com.example.agyandroid.compose.data.*

private val quotePrefixRegex = Regex("^\\s*(?:>\\s*)+")
private val headingOrListPrefixRegex = Regex("^\\s*(?:#{1,6}\\s+|[-*+]\\s+(?:\\[[ xX]\\]\\s+)?|\\d+\\.\\s+)")
private val taskCheckboxRegex = Regex("^\\s*\\[[ xX]\\]\\s+")

private fun isMarkdownRuleLine(line: String): Boolean {
    val compact = line.trim().replace(" ", "").replace("\t", "")
    return compact.length >= 3 &&
        (compact.all { it == '-' } || compact.all { it == '*' } || compact.all { it == '_' })
}

private fun isTableSeparatorLine(line: String): Boolean {
    if ('|' !in line && '-' !in line) return false
    var t = line.trim()
    if (t.startsWith("|")) t = t.drop(1)
    if (t.endsWith("|")) t = t.dropLast(1)
    val cells = t.split("|").map { it.trim() }
    return cells.isNotEmpty() && cells.all { cell ->
        cell.contains("-") && cell.replace("-", "").replace(":", "").trim().isEmpty()
    }
}

private fun splitTableRow(line: String): List<String> {
    var t = line.trim()
    if (t.startsWith("|")) t = t.drop(1)
    if (t.endsWith("|")) t = t.dropLast(1)
    return t.split("|").map { it.trim() }
}

private fun cleanInlineToPlain(raw: String): String {
    val spans = MarkdownParser.parseInline(raw.replace("![", "["))
    return buildString {
        for (span in spans) {
            if (span.math) {
                val parsed = MathParser.parse(span.text)
                if (parsed.truncated) {
                    append(span.text)
                } else {
                    for (run in flattenInlineMath(parsed.nodes)) append(run.text)
                }
            } else {
                append(span.text)
            }
        }
    }
}

internal fun cleanText(src: String): String {
    val normalized = skillDisplay(src).replace("\r\n", "\n")
    val lines = normalized.lines()
    var fenceChar = '\u0000'
    var fenceLen = 0
    var inMathBlock = false
    var inTable = false
    val out = ArrayList<String>(lines.size)

    for (idx in lines.indices) {
        val line = lines[idx]
        val trim = line.trimStart()
        val trimmed = trim.trimEnd()

        if (fenceLen > 0) {
            if (trimmed.length >= fenceLen && trimmed.all { it == fenceChar }) {
                fenceChar = '\u0000'
                fenceLen = 0
            } else {
                out.add(line)
            }
            continue
        }

        if (inMathBlock) {
            if (trimmed == "$$" || trimmed == "\\]") {
                inMathBlock = false
            } else {
                val parsed = MathParser.parse(trimmed)
                if (parsed.truncated) out.add(trimmed)
                else out.add(flattenInlineMath(parsed.nodes).joinToString("") { it.text }.ifBlank { trimmed })
            }
            continue
        }

        if (trim.startsWith("```") || trim.startsWith("~~~")) {
            val ch = trim.first()
            val count = trim.takeWhile { it == ch }.length
            val rest = trim.substring(count)
            // Backtick code fences cannot contain backticks in the info string;
            // prevents inline ```foo``` from swallowing the rest of the message.
            if (ch != '`' || '`' !in rest) {
                fenceChar = ch
                fenceLen = count
                inTable = false
                continue
            }
        }

        if (trimmed == "$$" || trimmed == "\\[") {
            inMathBlock = true
            inTable = false
            continue
        }

        if (trimmed.startsWith("$$") && trimmed.endsWith("$$") && trimmed.length > 4) {
            inTable = false
            val body = trimmed.substring(2, trimmed.length - 2).trim()
            val parsed = MathParser.parse(body)
            out.add(if (parsed.truncated) body else flattenInlineMath(parsed.nodes).joinToString("") { it.text }.ifBlank { body })
            continue
        }

        val dequoted = line.replace(quotePrefixRegex, "")
        val dequotedTrim = dequoted.trim()

        if (!inTable && '|' in dequotedTrim && idx + 1 < lines.size) {
            val nextDequoted = lines[idx + 1].replace(quotePrefixRegex, "")
            if (isTableSeparatorLine(nextDequoted)) {
                inTable = true
            }
        }
        if (inTable) {
            if (dequotedTrim.isEmpty() || '|' !in dequotedTrim) {
                inTable = false
            } else if (isTableSeparatorLine(dequotedTrim)) {
                continue
            } else {
                val cells = splitTableRow(dequotedTrim).map { cleanInlineToPlain(it) }
                out.add(cells.joinToString("  "))
                continue
            }
        }

        if (isMarkdownRuleLine(dequotedTrim)) {
            continue
        }

        val raw = dequoted
            .replace(headingOrListPrefixRegex, "")
            .replace(taskCheckboxRegex, "")
        out.add(cleanInlineToPlain(raw))
    }

    return out.joinToString("\n").trimEnd()
}

internal suspend fun exportHistory(fetch: suspend (Long) -> HistoryResponse): List<Message> {
    val rows = ArrayDeque<Message>()
    var before = 0L
    var version = 0
    do {
        val page = fetch(before)
        if (before == 0L) {
            version = page.timelineVersion
            val total = page.totalSeq ?: error("电脑未提供历史总数")
            if (total == 0L && page.messages.isEmpty()) return emptyList()
            before = total + 1
        }
        check(page.timelineVersion == version && page.messages.isNotEmpty()) { "历史为空或已变化，请刷新后重试" }
        for (row in page.messages.asReversed()) {
            check(row.seq > 0 && row.seq == before - 1) { "历史不连续，已停止导出，请重试" }
            rows.addFirst(row)
            before = row.seq
        }
    } while (before > 1)
    return rows.toList()
}

internal data class Note(val label: String, val body: String, val images: List<String> = emptyList(), val extra: Boolean = false)
internal fun toNotes(rows: List<Message>, name: String, only: Boolean) = buildList {
    for (m in rows) {
        if (!only && m.thought.isNotBlank()) add(Note("思考", m.thought, extra = true))
        if (m.role == Role.User || m.role == Role.Assistant) {
            val body = if (m.role == Role.User) skillDisplay(m.text) else m.text
            if (body.isNotBlank() || m.images.isNotEmpty())
                add(Note(if (m.role == Role.User) "我" else name, body, m.images))
        } else if (!only && m.text.isNotBlank() && m.text != m.thought) {
            add(Note(when (m.role) { Role.Tool -> "工具"; Role.Thought -> "思考"; else -> "系统" }, m.text, extra = true))
        }
        if (!only) {
            m.tool?.let { add(Note("工具 · " + it.title, listOf(it.kind, it.status, it.command, it.path, it.output).filter(String::isNotBlank).joinToString("\n"), extra = true)) }
            m.diff?.let { add(Note("变更 · " + it.path, "修改前\n" + it.oldText + "\n修改后\n" + it.newText, extra = true)) }
        }
    }
}

internal fun noteText(rows: List<Note>, md: Boolean) = rows.joinToString("\n\n") {
    (if (md) "## " else "") + it.label + "\n\n" + (if (md) it.body else cleanText(it.body)) +
        it.images.mapIndexed { i, _ -> "\n[图片 " + (i + 1) + "]" }.joinToString("")
}

private fun String.esc() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

private fun styledPlainText(nodes: List<MathNode>, transform: (Char) -> String): String = buildString {
    fun visit(list: List<MathNode>) {
        for (n in list) when (n) {
            is MathNode.Text -> n.value.forEach { append(transform(it)) }
            is MathNode.Number -> append(n.value)
            is MathNode.Operator -> append(n.symbol)
            is MathNode.Row -> visit(n.children)
            is MathNode.Styled -> n.literal?.let { append(it) } ?: visit(n.body)
            else -> {}
        }
    }
    visit(nodes)
}

private fun math(nodes: List<MathNode>): String = nodes.joinToString("", "<mrow>", "</mrow>") { n ->
    fun op(s: String) = "<mo>" + s.esc() + "</mo>"
    fun scripts(b: String, lo: List<MathNode>?, hi: List<MathNode>?, stack: Boolean): String = when {
        lo != null && hi != null -> if (stack) "<munderover>$b${math(lo)}${math(hi)}</munderover>" else "<msubsup>$b${math(lo)}${math(hi)}</msubsup>"
        lo != null -> if (stack) "<munder>$b${math(lo)}</munder>" else "<msub>$b${math(lo)}</msub>"
        hi != null -> if (stack) "<mover>$b${math(hi)}</mover>" else "<msup>$b${math(hi)}</msup>"
        else -> b
    }
    when (n) {
        is MathNode.Row -> math(n.children)
        is MathNode.Number -> "<mn>" + n.value.esc() + "</mn>"
        is MathNode.Text -> {
            val variant = when {
                n.bold && n.italic -> " bold-italic"
                n.bold -> " bold"
                !n.italic -> " normal"
                else -> ""
            }
            val attr = if (variant.isEmpty()) "" else " mathvariant=\"${variant.trim()}\""
            "<mi$attr>" + n.value.esc() + "</mi>"
        }
        is MathNode.Operator -> op(n.symbol)
        is MathNode.Fraction -> "<mfrac>" + math(n.numerator) + math(n.denominator) + "</mfrac>"
        is MathNode.Sqrt -> if (n.index == null) "<msqrt>" + math(n.radicand) + "</msqrt>" else "<mroot>" + math(n.radicand) + math(n.index) + "</mroot>"
        is MathNode.Script -> scripts(math(listOf(n.base)), n.sub, n.sup, stack = false)
        is MathNode.BigOp -> scripts(op(n.symbol), n.lower, n.upper, stack = MathParser.stacksLimits(n.symbol))
        is MathNode.Delimited -> buildString {
            append("<mrow>")
            if (n.left.isNotEmpty()) append(op(n.left))
            append(math(n.body))
            if (n.right.isNotEmpty()) append(op(n.right))
            append("</mrow>")
        }
        is MathNode.Styled -> when {
            n.literal != null -> "<mtext>" + n.literal.esc() + "</mtext>"
            n.kind == MathNode.StyleKind.BLACKBOARD -> {
                val mapped = styledPlainText(n.body) { blackboardText(it) }
                if (mapped.isNotEmpty()) "<mi mathvariant=\"normal\">" + mapped.esc() + "</mi>" else math(n.body)
            }
            n.kind == MathNode.StyleKind.BOLD -> "<mstyle mathvariant=\"bold\">" + math(n.body) + "</mstyle>"
            n.kind == MathNode.StyleKind.CAL -> "<mstyle mathvariant=\"script\">" + math(n.body) + "</mstyle>"
            n.kind == MathNode.StyleKind.ROMAN || n.kind == MathNode.StyleKind.TEXT || n.kind == MathNode.StyleKind.OPERATOR ->
                "<mstyle mathvariant=\"normal\">" + math(n.body) + "</mstyle>"
            else -> math(n.body)
        }
        is MathNode.Accent -> {
            val mark = when (n.kind) {
                MathNode.AccentKind.HAT -> "^"
                MathNode.AccentKind.BAR -> "¯"
                MathNode.AccentKind.TILDE -> "~"
                MathNode.AccentKind.VEC -> "→"
                MathNode.AccentKind.DOT -> "·"
                MathNode.AccentKind.DDOT -> "¨"
                MathNode.AccentKind.OVERLINE -> "¯"
            }
            "<mover>" + math(n.body) + op(mark) + "</mover>"
        }
        is MathNode.Matrix -> {
            val (left, right) = when (n.style) {
                MathNode.MatrixStyle.PLAIN, MathNode.MatrixStyle.ALIGNED -> "" to ""
                MathNode.MatrixStyle.PAREN -> "(" to ")"
                MathNode.MatrixStyle.BRACKET -> "[" to "]"
                MathNode.MatrixStyle.VBAR -> "|" to "|"
                MathNode.MatrixStyle.CASES -> "{" to ""
            }
            buildString {
                append("<mrow>")
                if (left.isNotEmpty()) append(op(left))
                append("<mtable>")
                for (row in n.rows) {
                    append("<mtr>")
                    for (cell in row) append("<mtd>").append(math(cell)).append("</mtd>")
                    append("</mtr>")
                }
                append("</mtable>")
                if (right.isNotEmpty()) append(op(right))
                append("</mrow>")
            }
        }
    }
}

private fun formula(raw: String): String {
    val parsed = MathParser.parse(raw)
    if (parsed.truncated) {
        return "<code class=\"eq-raw\">" + raw.esc() + "</code>"
    }
    return "<math title=\"" + raw.esc() + "\">" + math(parsed.nodes) + "</math>"
}

private fun spans(s: List<InlineSpan>): String = s.joinToString("") {
    var v = if (it.math) formula(it.text) else it.text.esc()
    if (it.bold) v = "<strong>$v</strong>"
    if (it.italic) v = "<em>$v</em>"
    if (it.code) v = "<code>$v</code>"
    if (it.link?.startsWith("https://") == true || it.link?.startsWith("http://") == true)
        v = "<a rel=noreferrer href=\"" + it.link.esc() + "\">$v</a>"
    v
}

private val keywords = Regex("""\b(fun|val|var|let|def|func|function|const|class|return|for|while|if|else|import|package|public|private|true|false|null|in|async|await|from|try|catch|SELECT|WHERE)\b""")
private fun htmlBody(text: String) = MarkdownParser.parse(text).joinToString("\n") { b ->
    when (b) {
        is MarkdownBlock.Heading -> {
            val tag = "h" + (b.level + 2).coerceIn(3, 6)
            "<$tag>" + spans(b.spans) + "</$tag>"
        }
        is MarkdownBlock.Paragraph -> "<p>" + spans(b.spans) + "</p>"
        is MarkdownBlock.Quote -> "<blockquote>" + spans(b.spans) + "</blockquote>"
        is MarkdownBlock.MathBlock -> "<div class=eq>" + formula(b.latex) + "</div>"
        is MarkdownBlock.CodeBlock -> "<section><div class=code-bar><small>" + b.language.esc() +
            "</small><button onclick='copyCode(this)'>复制代码</button></div><pre><code>" +
            keywords.replace(b.code.esc()) { "<b>" + it.value + "</b>" } + "</code></pre></section>"
        is MarkdownBlock.BulletList -> b.items.joinToString("", "<ul>", "</ul>") { "<li>" + spans(it) + "</li>" }
        is MarkdownBlock.OrderedList -> b.items.joinToString("", "<ol start=" + b.start + ">", "</ol>") { "<li>" + spans(it) + "</li>" }
        is MarkdownBlock.Table -> buildString {
            append("<div class=grid><table><thead><tr>")
            b.headers.forEach { append("<th>").append(spans(it)).append("</th>") }
            append("</tr></thead><tbody>")
            b.rows.forEach { row ->
                append("<tr>")
                row.forEach { append("<td>").append(spans(it)).append("</td>") }
                append("</tr>")
            }
            append("</tbody></table></div>")
        }
        MarkdownBlock.Rule -> "<hr>"
    }
}

internal fun notebook(title: String, notes: List<Note>, image: (String) -> String) = buildString {
    append("""<!doctype html><html lang="zh-CN"><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>""")
    append(title.esc())
    append("""</title><style>
    html{--paper:#f6f4ee;--card:white;--ink:#232a30;--accent:#316c67;--line:#858a922f;scroll-behavior:smooth}
    html.dark{--paper:#14171b;--card:#1e2329;--ink:#e6e9ea;--accent:#8fdbc9}
    body{margin:auto;padding:4vw;max-width:850px;background:var(--paper);color:var(--ink);font:16px/1.85 system-ui,sans-serif;overflow-wrap:anywhere}
    header{display:flex;gap:10px;align-items:center;color:var(--accent);letter-spacing:2px}
    header span{flex:1}h1{font:700 clamp(28px,5vw,44px)/1.4 Georgia,serif}
    h2,summary{font-size:15px;color:var(--accent);margin:0;cursor:pointer}
    article,details{background:var(--card);border-radius:18px;margin:20px 0;padding:clamp(16px,4vw,34px)}
    a{color:var(--accent)}nav a{display:block;padding:6px;border-bottom:1px solid var(--line);text-decoration:none}
    blockquote{margin:1em 0;border-left:3px solid var(--accent);padding-left:18px}
    button{cursor:pointer;border:1px solid var(--line);border-radius:20px;background:var(--card);color:inherit;padding:7px 13px}
    section{background:#18212b;color:#e3ebf2;padding:15px;border-radius:12px;margin:12px 0}
    .code-bar{display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:6px}
    .code-bar small{color:#9ab0c2}
    .code-bar button{background:#273342;color:#e3ebf2;border-color:#3a4a5e;padding:4px 10px;font-size:12px}
    pre,.grid,.eq{overflow:auto}pre{margin:0;padding:6px 0}pre b{color:#87dbc8}
    .eq{text-align:center;font-size:1.25em}.eq-raw{font-family:ui-monospace,monospace;font-size:.9em}
    table{border-collapse:collapse}th,td{border:1px solid var(--line);padding:6px 12px;text-align:left}th{font-weight:bold}img{max-width:100%;border-radius:10px}
    @media print{html.dark,html{--ink:black;--paper:white;--card:white;--accent:#23534c}button,header{display:none}article,details{padding:0}pre{white-space:pre-wrap}section,pre b{background:white;color:black}.grid,.eq{overflow:visible}h2,h3{break-after:avoid}}
    </style><body><header><span>AGY / 对话笔记</span><button onclick="document.documentElement.classList.toggle('dark')">切换主题</button><button onclick="print()">打印 / PDF</button></header><h1>""")
    append(title.esc()).append("</h1><nav>")
    notes.forEachIndexed { i, n -> if (n.label == "我") append("<a href='#m$i'>" + cleanText(n.body.take(90)).take(48).ifBlank { "图片提问" }.esc() + "</a>") }
    append("</nav>")
    notes.forEachIndexed { i, n ->
        val tag = if (n.extra) "details" else "article"
        val h = if (n.extra) "summary" else "h2"
        append("<$tag id='m$i'><$h>" + n.label.esc() + "</$h>")
        append(htmlBody(n.body))
        n.images.forEach { append(image(it)) }
        append("</$tag>")
    }
    append("""<script>
    if(matchMedia('(prefers-color-scheme: dark)').matches)document.documentElement.classList.add('dark');
    async function copyCode(b){let t=b.closest('section').querySelector('code').textContent;try{await navigator.clipboard.writeText(t);b.textContent='已复制'}catch{let a=document.createElement('textarea');a.value=t;document.body.append(a);a.select();b.textContent=document.execCommand('copy')?'已复制':'请手动复制';a.remove()}}
    onbeforeprint=()=>document.querySelectorAll('details:not([open])').forEach(d=>{d.dataset.restore=1;d.open=true});
    onafterprint=()=>document.querySelectorAll('[data-restore]').forEach(d=>{d.open=false;delete d.dataset.restore});
    </script></body></html>""")
}
