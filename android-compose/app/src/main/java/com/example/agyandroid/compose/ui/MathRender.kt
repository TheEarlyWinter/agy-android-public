package com.example.agyandroid.compose.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

// F9: the pure-native math renderer. No WebView, no third-party layout
// engine — fractions are a Column with a real hairline, radicals and matrix
// brackets are Canvas strokes, and every formula is pre-parsed on a
// background thread through MathCache so the frame thread only measures.

/** One flattened run of an inline formula; [script] > 0 raises, < 0 lowers. */
internal data class InlineMathRun(
    val text: String,
    val script: Int = 0,
    val italic: Boolean = false,
    val bold: Boolean = false
)

/**
 * Parsed formulas and inline run lists, keyed by the raw LaTeX. Both maps
 * are LRU-bounded and synchronized: block formulas are written from the
 * markdown warm-up thread, inline ones from composition and warm-up.
 */
internal object MathCache {
    private const val MAX_FORMULAS = 64
    private const val MAX_INLINE = 128

    private val formulas = object : LinkedHashMap<String, MathFormula>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MathFormula>
        ): Boolean = size > MAX_FORMULAS
    }

    private val inlines = object : LinkedHashMap<String, List<InlineMathRun>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<InlineMathRun>>
        ): Boolean = size > MAX_INLINE
    }

    @Synchronized
    fun formula(latex: String): MathFormula = formulas.getOrPut(latex) { MathParser.parse(latex) }

    @Synchronized
    fun warmFormula(latex: String) {
        if (!formulas.containsKey(latex)) formulas[latex] = MathParser.parse(latex)
    }

    @Synchronized
    fun inline(latex: String): List<InlineMathRun> = inlines.getOrPut(latex) {
        flattenInlineMath(MathParser.parse(latex).nodes)
    }

    @Synchronized
    fun warmInline(latex: String) {
        if (!inlines.containsKey(latex)) {
            inlines[latex] = flattenInlineMath(MathParser.parse(latex).nodes)
        }
    }
}

// -- pure layout helpers (JVM-tested) --------------------------------------

/** Font size shrinks by 0.82 per nesting level, never below 11sp. */
internal fun mathFontSp(base: Float, levels: Float): Float {
    var size = base
    var remaining = levels
    while (remaining > 0f) {
        size *= 0.82f
        remaining -= 1f
    }
    return size.coerceAtLeast(11f)
}

/** `\mathbb` letters that have a real glyph; unknown letters pass through. */
internal fun blackboardChar(c: Char): Char? = when (c) {
    'R' -> 'ℝ'
    'N' -> 'ℕ'
    'Z' -> 'ℤ'
    'Q' -> 'ℚ'
    'C' -> 'ℂ'
    'P' -> 'ℙ'
    'H' -> 'ℍ'
    else -> null
}

/**
 * The blackboard glyph for one letter as text. 𝔼 (U+1D53C) is a surrogate
 * pair — two UTF-16 chars — so it cannot ride the Char-returning
 * [blackboardChar] above; renderers append this String form instead.
 */
internal fun blackboardText(c: Char): String = when (c) {
    'E' -> "𝔼"
    else -> blackboardChar(c)?.toString() ?: c.toString()
}

internal fun accentCombining(kind: MathNode.AccentKind): String = when (kind) {
    MathNode.AccentKind.HAT -> "\u0302"
    MathNode.AccentKind.BAR -> "\u0304"
    MathNode.AccentKind.TILDE -> "\u0303"
    MathNode.AccentKind.VEC -> "\u20D7"
    MathNode.AccentKind.DOT -> "\u0307"
    MathNode.AccentKind.DDOT -> "\u0308"
    MathNode.AccentKind.OVERLINE -> "\u0305"
}

private fun cubicBezier(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
    val u = 1f - t
    return u * u * u * p0 + 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t * p3
}

/** Width of the radical tick for a formula [heightPx] tall. */
internal fun radicalTailWidth(heightPx: Float): Float = (heightPx * 0.62f).coerceAtLeast(6f)

/**
 * The radical outline: down-stroke, valley, up-stroke, then the overline
 * that runs across the whole radicand. Points are (x, y) pairs in px.
 */
internal fun radicalPolyline(w: Float, h: Float, tail: Float): FloatArray {
    val apex = h * 0.04f
    val safeTail = tail.coerceIn(1f, w.coerceAtLeast(1f))
    return floatArrayOf(
        0f, h * 0.55f,
        safeTail * 0.42f, h * 0.74f,
        safeTail * 0.74f, apex,
        w, apex
    )
}

/** A stretched parenthesis sampled as a polyline inside [0,w] x [0,h]. */
internal fun parenPolyline(w: Float, h: Float, left: Boolean, segments: Int = 14): FloatArray {
    val count = segments.coerceAtLeast(2)
    val out = FloatArray((count + 1) * 2)
    for (s in 0..count) {
        val t = s.toFloat() / count
        val x = cubicBezier(w, 0f, 0f, w, t)
        out[s * 2] = if (left) x else w - x
        out[s * 2 + 1] = cubicBezier(0f, h * 0.18f, h * 0.82f, h, t)
    }
    return out
}

/** A `cases` left brace sampled as a polyline (cusp on the middle-left). */
internal fun bracePolyline(w: Float, h: Float, segments: Int = 10): FloatArray {
    val count = segments.coerceAtLeast(2)
    val out = FloatArray((count * 2 + 1) * 2)
    var index = 0
    for (s in 0..count) {
        val t = s.toFloat() / count
        out[index++] = cubicBezier(w, w * 0.22f, w * 0.22f, 0f, t)
        out[index++] = cubicBezier(0f, h * 0.06f, h * 0.44f, h * 0.5f, t)
    }
    for (s in 1..count) {
        val t = s.toFloat() / count
        out[index++] = cubicBezier(0f, w * 0.22f, w * 0.22f, w, t)
        out[index++] = cubicBezier(h * 0.5f, h * 0.56f, h * 0.94f, h, t)
    }
    return out
}

/** Side bracket width for a matrix [heightPx] tall, clamped to stay sane. */
internal fun matrixBracketWidth(heightPx: Float): Float = (heightPx * 0.14f).coerceIn(5f, 22f)

// -- inline flattening (what annotated() appends) --------------------------

private class InlineMathFlattener {
    val out = ArrayList<InlineMathRun>()

    fun emit(text: String, script: Int, italic: Boolean, bold: Boolean) {
        if (text.isEmpty()) return
        val last = out.lastOrNull()
        if (last != null && last.script == script && last.italic == italic && last.bold == bold) {
            out[out.size - 1] = last.copy(text = last.text + text)
        } else {
            out += InlineMathRun(text, script, italic, bold)
        }
    }

    fun walkAll(list: List<MathNode>?, script: Int, bold: Boolean, upright: Boolean) {
        if (list == null) return
        for (node in list) walk(node, script, bold, upright)
    }

    private fun needsParens(list: List<MathNode>): Boolean {
        if (list.size > 1) return true
        val only = list.singleOrNull()
        return only is MathNode.Fraction || only is MathNode.BigOp || only is MathNode.Sqrt
    }

    fun walk(node: MathNode, script: Int, bold: Boolean, upright: Boolean) {
        when (node) {
            is MathNode.Row -> walkAll(node.children, script, bold, upright)
            is MathNode.Text ->
                emit(node.value, script, node.italic && !upright, bold || node.bold)
            is MathNode.Number -> emit(node.value, script, italic = false, bold = bold)
            is MathNode.Operator -> emit(node.symbol, script, italic = false, bold = bold)
            is MathNode.Fraction -> {
                val wrapNumerator = needsParens(node.numerator)
                if (wrapNumerator) emit("(", script, false, bold)
                walkAll(node.numerator, script, bold, upright)
                if (wrapNumerator) emit(")", script, false, bold)
                emit("/", script, false, bold)
                val wrapDenominator = needsParens(node.denominator)
                if (wrapDenominator) emit("(", script, false, bold)
                walkAll(node.denominator, script, bold, upright)
                if (wrapDenominator) emit(")", script, false, bold)
            }
            is MathNode.Sqrt -> {
                // The root index (\sqrt[3]{x}) rides as a raised run before
                // the radical, the way TeX sets it — never dropped.
                node.index?.let { walkAll(it, script + 1, bold, upright) }
                emit("√", script, false, bold)
                val wrap = needsParens(node.radicand)
                if (wrap) emit("(", script, false, bold)
                walkAll(node.radicand, script, bold, upright)
                if (wrap) emit(")", script, false, bold)
            }
            is MathNode.Script -> {
                walk(node.base, script, bold, upright)
                node.sub?.let { walkAll(it, script - 1, bold, upright) }
                node.sup?.let { walkAll(it, script + 1, bold, upright) }
            }
            is MathNode.BigOp -> {
                emit(node.symbol, script, italic = false, bold = bold)
                node.lower?.let { walkAll(it, script - 1, bold, upright = true) }
                node.upper?.let { walkAll(it, script + 1, bold, upright = true) }
            }
            is MathNode.Delimited -> {
                emit(node.left, script, false, bold)
                walkAll(node.body, script, bold, upright)
                emit(node.right, script, false, bold)
            }
            is MathNode.Matrix -> {
                val open = when (node.style) {
                    MathNode.MatrixStyle.PAREN -> "("
                    MathNode.MatrixStyle.BRACKET -> "["
                    MathNode.MatrixStyle.VBAR -> "|"
                    MathNode.MatrixStyle.CASES -> "{"
                    MathNode.MatrixStyle.PLAIN, MathNode.MatrixStyle.ALIGNED -> ""
                }
                val close = when (node.style) {
                    MathNode.MatrixStyle.PAREN -> ")"
                    MathNode.MatrixStyle.BRACKET -> "]"
                    MathNode.MatrixStyle.VBAR -> "|"
                    else -> ""
                }
                emit(open, script, false, bold)
                node.rows.forEachIndexed { rowIndex, row ->
                    if (rowIndex > 0) emit("; ", script, false, bold)
                    row.forEachIndexed { cellIndex, cell ->
                        if (cellIndex > 0) emit(" ", script, false, bold)
                        walkAll(cell, script, bold, upright)
                    }
                }
                emit(close, script, false, bold)
            }
            is MathNode.Accent -> {
                walkAll(node.body, script, bold, upright)
                val mark = accentCombining(node.kind)
                val last = out.lastOrNull()
                if (last != null) out[out.size - 1] = last.copy(text = last.text + mark)
                else emit(mark, script, false, bold)
            }
            is MathNode.Styled -> when (node.kind) {
                MathNode.StyleKind.TEXT, MathNode.StyleKind.OPERATOR ->
                    emit(node.literal.orEmpty(), script, italic = false, bold = bold)
                MathNode.StyleKind.BLACKBOARD -> {
                    for (child in node.body) {
                        if (child is MathNode.Text) {
                            val mapped = buildString {
                                for (c in child.value) append(blackboardText(c))
                            }
                            emit(mapped, script, italic = false, bold = true)
                        } else {
                            walk(child, script, bold, upright)
                        }
                    }
                }
                MathNode.StyleKind.BOLD -> walkAll(node.body, script, bold = true, upright = true)
                MathNode.StyleKind.ROMAN -> walkAll(node.body, script, bold, upright = true)
                MathNode.StyleKind.CAL -> walkAll(node.body, script, bold, upright)
            }
        }
    }
}

/**
 * Flattens an inline formula into baseline runs: digits and operators
 * upright, variables italic, scripts a level up or down. `\frac` becomes
 * `a/b` (parenthesised when an operand is compound), `\sqrt` becomes `√x`.
 */
internal fun flattenInlineMath(nodes: List<MathNode>): List<InlineMathRun> =
    InlineMathFlattener().apply { walkAll(nodes, 0, bold = false, upright = false) }.out

// -- block formula card ----------------------------------------------------

@Composable
internal fun MathBlockView(latex: String, palette: Palette) {
    val formula = remember(latex) { MathCache.formula(latex) }
    val context = LocalContext.current
    var copied by remember(latex) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.subtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 4.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (copied) "已复制" else "公式",
                fontSize = 11.sp,
                color = palette.muted
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                        as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("LaTeX", latex))
                    copied = true
                },
                modifier = Modifier.width(30.dp).height(30.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Copy,
                    contentDescription = "复制 LaTeX",
                    tint = palette.muted,
                    modifier = Modifier.width(15.dp).height(15.dp)
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 16.dp, bottom = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            if (formula.truncated) {
                Text(
                    text = latex,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = palette.text,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MathNodeRow(formula.nodes, 20f, 0, palette)
                }
            }
        }
    }
}

// -- block layout nodes ----------------------------------------------------

@Composable
internal fun MathNodeRow(
    nodes: List<MathNode>,
    fontSp: Float,
    depth: Int,
    palette: Palette,
    bold: Boolean = false,
    upright: Boolean = false
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (node in nodes) {
            MathNodeView(node, fontSp, depth, palette, bold, upright)
        }
    }
}

@Composable
private fun MathText(
    value: String,
    fontSp: Float,
    palette: Palette,
    italic: Boolean,
    bold: Boolean = false
) {
    if (value.isEmpty()) return
    Text(
        text = value,
        fontSize = fontSp.sp,
        lineHeight = (fontSp * 1.2f).sp,
        color = palette.text,
        fontFamily = FontFamily.Serif,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal
    )
}

@Composable
private fun MathNodeView(
    node: MathNode,
    fontSp: Float,
    depth: Int,
    palette: Palette,
    bold: Boolean,
    upright: Boolean
) {
    when (node) {
        is MathNode.Row -> MathNodeRow(node.children, fontSp, depth, palette, bold, upright)
        is MathNode.Text -> MathText(
            node.value, fontSp, palette,
            italic = node.italic && !upright, bold = bold || node.bold
        )
        is MathNode.Number -> MathText(node.value, fontSp, palette, italic = false, bold = bold)
        is MathNode.Operator -> MathText(node.symbol, fontSp, palette, italic = false, bold = bold)
        is MathNode.Fraction -> FractionView(node, fontSp, depth, palette)
        is MathNode.Sqrt -> SqrtView(node.index, node.radicand, fontSp, depth, palette)
        is MathNode.Script -> Row(verticalAlignment = Alignment.CenterVertically) {
            MathNodeView(node.base, fontSp, depth, palette, bold, upright)
            val lift = (fontSp * 0.42f).dp
            Column {
                if (node.sup == null && node.sub != null) {
                    Spacer(Modifier.height(lift))
                }
                node.sup?.let { MathNodeRow(it, mathFontSp(fontSp, 1f), depth + 1, palette, bold) }
                node.sub?.let { MathNodeRow(it, mathFontSp(fontSp, 1f), depth + 1, palette, bold) }
                if (node.sup != null && node.sub == null) {
                    Spacer(Modifier.height(lift))
                }
            }
        }
        is MathNode.BigOp -> {
            val wordSymbol = node.symbol.isNotEmpty() && node.symbol.first().isLetter()
            val symbolSize = if (wordSymbol) fontSp else (fontSp * 1.4f).coerceAtLeast(12f)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                node.upper?.let {
                    MathNodeRow(it, mathFontSp(fontSp, 1f), depth + 1, palette, bold)
                }
                MathText(node.symbol, symbolSize, palette, italic = false)
                node.lower?.let {
                    MathNodeRow(it, mathFontSp(fontSp, 1f), depth + 1, palette, bold)
                }
            }
        }
        is MathNode.Delimited -> Row(verticalAlignment = Alignment.CenterVertically) {
            if (node.left.isNotEmpty()) {
                MathText(node.left, fontSp * 1.2f, palette, italic = false)
            }
            MathNodeRow(node.body, fontSp, depth + 1, palette, bold, upright)
            if (node.right.isNotEmpty()) {
                MathText(node.right, fontSp * 1.2f, palette, italic = false)
            }
        }
        is MathNode.Matrix -> MatrixView(node, fontSp, depth, palette)
        is MathNode.Accent -> AccentView(node, fontSp, depth, palette)
        is MathNode.Styled -> when (node.kind) {
            MathNode.StyleKind.TEXT, MathNode.StyleKind.OPERATOR ->
                MathText(node.literal.orEmpty(), fontSp, palette, italic = false)
            MathNode.StyleKind.BOLD ->
                MathNodeRow(node.body, fontSp, depth, palette, bold = true, upright = true)
            MathNode.StyleKind.ROMAN ->
                MathNodeRow(node.body, fontSp, depth, palette, bold, upright = true)
            MathNode.StyleKind.CAL ->
                MathNodeRow(node.body, fontSp, depth, palette, bold, upright)
            MathNode.StyleKind.BLACKBOARD -> Row(verticalAlignment = Alignment.CenterVertically) {
                for (child in node.body) {
                    if (child is MathNode.Text) {
                        val mapped = buildString {
                            for (c in child.value) append(blackboardText(c))
                        }
                        MathText(mapped, fontSp, palette, italic = false, bold = true)
                    } else {
                        MathNodeView(child, fontSp, depth, palette, bold, upright)
                    }
                }
            }
        }
    }
}

@Composable
private fun FractionView(
    node: MathNode.Fraction,
    fontSp: Float,
    depth: Int,
    palette: Palette
) {
    val density = LocalDensity.current
    val gapPx = with(density) { 2.dp.roundToPx() }
    val stroke = with(density) { 1.dp.toPx() }.coerceAtLeast(1f)
    val lineColor = palette.text.copy(alpha = 0.75f)
    val small = mathFontSp(fontSp, 1f)
    Layout(
        modifier = Modifier.padding(horizontal = 2.dp),
        content = {
            MathNodeRow(node.numerator, small, depth + 1, palette)
            Spacer(
                Modifier.drawBehind {
                    drawLine(
                        color = lineColor,
                        start = Offset(0f, size.height / 2f),
                        end = Offset(size.width, size.height / 2f),
                        strokeWidth = stroke
                    )
                }
            )
            MathNodeRow(node.denominator, small, depth + 1, palette)
        }
    ) { measurables, _ ->
        val numerator = measurables[0].measure(Constraints())
        val denominator = measurables[2].measure(Constraints())
        val width = max(numerator.width, denominator.width).coerceAtLeast(10)
        val lineHeight = stroke.roundToInt().coerceAtLeast(1)
        val line = measurables[1].measure(Constraints.fixed(width, lineHeight))
        val height = numerator.height + gapPx + lineHeight + gapPx + denominator.height
        layout(width, height) {
            numerator.place((width - numerator.width) / 2, 0)
            line.place(0, numerator.height + gapPx)
            denominator.place(
                (width - denominator.width) / 2,
                numerator.height + gapPx + lineHeight + gapPx
            )
        }
    }
}

@Composable
private fun SqrtView(
    indexNodes: List<MathNode>?,
    radicand: List<MathNode>,
    fontSp: Float,
    depth: Int,
    palette: Palette
) {
    val stroke = with(LocalDensity.current) { 1.4.dp.toPx() }
    val hasIndex = indexNodes != null && indexNodes.isNotEmpty()
    Layout(
        content = {
            if (hasIndex) {
                MathNodeRow(indexNodes!!, mathFontSp(fontSp, 1f), depth + 1, palette)
            }
            Spacer(
                Modifier.drawBehind {
                    val tail = radicalTailWidth(size.height)
                    drawPolyline(radicalPolyline(size.width, size.height, tail), palette.text, stroke)
                }
            )
            MathNodeRow(radicand, fontSp, depth + 1, palette)
        }
    ) { measurables, _ ->
        var cursor = 0
        val indexPlaceable = if (hasIndex) measurables[cursor++].measure(Constraints()) else null
        val markMeasurable = measurables[cursor++]
        val body = measurables[cursor].measure(Constraints())
        val topPad = (body.height * 0.14f).coerceAtLeast(3f)
        val markHeight = (body.height + topPad).coerceAtLeast(8f).roundToInt()
        val tail = radicalTailWidth(markHeight.toFloat())
        val markWidth = (tail + body.width).roundToInt().coerceAtLeast(2)
        val mark = markMeasurable.measure(Constraints.fixed(markWidth, markHeight))
        val indexWidth = indexPlaceable?.width ?: 0
        layout(indexWidth + mark.width, markHeight) {
            indexPlaceable?.place(0, 0)
            mark.place(indexWidth, 0)
            body.place(indexWidth + tail.roundToInt(), markHeight - body.height)
        }
    }
}

@Composable
private fun MatrixView(
    node: MathNode.Matrix,
    fontSp: Float,
    depth: Int,
    palette: Palette
) {
    val stroke = with(LocalDensity.current) { 1.3.dp.toPx() }
    val hasLeft = node.style != MathNode.MatrixStyle.PLAIN &&
        node.style != MathNode.MatrixStyle.ALIGNED
    val hasRight = node.style == MathNode.MatrixStyle.PAREN ||
        node.style == MathNode.MatrixStyle.BRACKET ||
        node.style == MathNode.MatrixStyle.VBAR
    Layout(
        content = {
            if (hasLeft) {
                Spacer(
                    Modifier.drawBehind {
                        val w = size.width
                        val h = size.height
                        when (node.style) {
                            MathNode.MatrixStyle.PAREN ->
                                drawPolyline(parenPolyline(w, h, left = true), palette.text, stroke)
                            MathNode.MatrixStyle.BRACKET ->
                                drawPolyline(squareBracketPolyline(w, h, left = true), palette.text, stroke)
                            MathNode.MatrixStyle.VBAR ->
                                drawLine(palette.text, Offset(w / 2f, 0f), Offset(w / 2f, h), stroke)
                            MathNode.MatrixStyle.CASES ->
                                drawPolyline(bracePolyline(w, h), palette.text, stroke)
                            else -> Unit
                        }
                    }
                )
            }
            Column(modifier = Modifier.padding(horizontal = 4.dp)) {
                node.rows.forEachIndexed { rowIndex, row ->
                    if (rowIndex > 0) Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        row.forEachIndexed { cellIndex, cell ->
                            if (cellIndex > 0) Spacer(Modifier.width(10.dp))
                            MathNodeRow(cell, mathFontSp(fontSp, 1f), depth + 1, palette)
                        }
                    }
                }
            }
            if (hasRight) {
                Spacer(
                    Modifier.drawBehind {
                        val w = size.width
                        val h = size.height
                        when (node.style) {
                            MathNode.MatrixStyle.PAREN ->
                                drawPolyline(parenPolyline(w, h, left = false), palette.text, stroke)
                            MathNode.MatrixStyle.BRACKET ->
                                drawPolyline(squareBracketPolyline(w, h, left = false), palette.text, stroke)
                            MathNode.MatrixStyle.VBAR ->
                                drawLine(palette.text, Offset(w / 2f, 0f), Offset(w / 2f, h), stroke)
                            else -> Unit
                        }
                    }
                )
            }
        }
    ) { measurables, _ ->
        var cursor = 0
        val leftMeasurable = if (hasLeft) measurables[cursor++] else null
        val gridMeasurable = measurables[cursor++]
        val rightMeasurable = if (hasRight) measurables[cursor] else null
        val grid = gridMeasurable.measure(Constraints())
        val heightPx = grid.height.coerceAtLeast(1)
        val bracketWidth = matrixBracketWidth(heightPx.toFloat()).roundToInt().coerceAtLeast(2)
        val left = leftMeasurable?.measure(Constraints.fixed(bracketWidth, heightPx))
        val right = rightMeasurable?.measure(Constraints.fixed(bracketWidth, heightPx))
        val totalWidth = (left?.width ?: 0) + grid.width + (right?.width ?: 0)
        layout(totalWidth, heightPx) {
            var x = 0
            left?.let {
                it.place(x, 0)
                x += it.width
            }
            grid.place(x, 0)
            x += grid.width
            right?.place(x, 0)
        }
    }
}

@Composable
private fun AccentView(
    node: MathNode.Accent,
    fontSp: Float,
    depth: Int,
    palette: Palette
) {
    val density = LocalDensity.current
    val clearance = with(density) { 3.dp }
    val stroke = with(density) { 1.2.dp.toPx() }
    when (node.kind) {
        MathNode.AccentKind.OVERLINE, MathNode.AccentKind.BAR -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.drawBehind {
                drawLine(
                    color = palette.text,
                    start = Offset(0f, stroke / 2f),
                    end = Offset(size.width, stroke / 2f),
                    strokeWidth = stroke
                )
            }
        ) {
            Spacer(Modifier.height(clearance))
            MathNodeRow(node.body, fontSp, depth + 1, palette)
        }
        MathNode.AccentKind.VEC -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.drawBehind {
                val y = stroke / 2f
                drawLine(palette.text, Offset(0f, y), Offset(size.width, y), stroke)
                val head = stroke * 2.4f
                drawLine(
                    palette.text,
                    Offset(size.width - head, y - head * 0.6f),
                    Offset(size.width, y),
                    stroke
                )
                drawLine(
                    palette.text,
                    Offset(size.width - head, y + head * 0.6f),
                    Offset(size.width, y),
                    stroke
                )
            }
        ) {
            Spacer(Modifier.height(clearance))
            MathNodeRow(node.body, fontSp, depth + 1, palette)
        }
        else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = accentMark(node.kind),
                fontSize = (fontSp * 0.9f).sp,
                color = palette.text,
                fontFamily = FontFamily.Serif
            )
            MathNodeRow(node.body, fontSp, depth + 1, palette)
        }
    }
}

private fun accentMark(kind: MathNode.AccentKind): String = when (kind) {
    MathNode.AccentKind.HAT -> "^"
    MathNode.AccentKind.TILDE -> "~"
    MathNode.AccentKind.DOT -> "˙"
    MathNode.AccentKind.DDOT -> "¨"
    MathNode.AccentKind.VEC, MathNode.AccentKind.BAR, MathNode.AccentKind.OVERLINE -> "^"
}

private fun squareBracketPolyline(w: Float, h: Float, left: Boolean): FloatArray {
    val edge = if (left) 0f else w
    return floatArrayOf(
        edge, 0f,
        if (left) w else 0f, 0f,
        edge, 0f,
        edge, h,
        if (left) w else 0f, h
    )
}

private fun DrawScope.drawPolyline(points: FloatArray, color: Color, strokeWidth: Float) {
    if (points.size < 4) return
    val path = Path()
    path.moveTo(points[0], points[1])
    var index = 2
    while (index + 1 < points.size) {
        path.lineTo(points[index], points[index + 1])
        index += 2
    }
    drawPath(path = path, color = color, style = Stroke(width = strokeWidth))
}
