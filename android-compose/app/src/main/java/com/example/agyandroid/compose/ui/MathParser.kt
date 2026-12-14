package com.example.agyandroid.compose.ui

// F9: a small, total LaTeX math parser.
//
// Scope is the math a chat model actually emits: fractions, roots, scripts,
// big operators, \left..\right delimiters, matrix/cases/aligned environments,
// accents and the common symbol vocabulary. Anything outside it degrades to
// its literal source text — the parser never throws, never loops and never
// allocates more than MAX_NODES nodes, so a truncated stream or a hostile
// message can only cost a few milliseconds.

object MathParser {

    /** Hard recursion ceiling for braces / arguments. */
    const val MAX_DEPTH = 16

    /** Hard ceiling for nodes produced out of one formula. */
    const val MAX_NODES = 512

    /** Sources longer than this fall back to raw text outright. */
    private const val MAX_SOURCE = 4000

    // -- symbol vocabulary (every value stays outside U+2600..U+27BF and
    //    U+1F300..U+1FAFF, the app's static no-emoji gate) ----------------

    internal val GREEK_LOWER: Set<String> = setOf(
        "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta",
        "eta", "theta", "vartheta", "iota", "kappa", "lambda", "mu", "nu",
        "xi", "omicron", "pi", "varpi", "rho", "varrho", "sigma", "varsigma",
        "tau", "upsilon", "phi", "varphi", "chi", "psi", "omega"
    )

    internal val MATH_SYMBOLS: Map<String, String> = mapOf(
        // Greek lowercase.
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
        "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η",
        "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
        "omicron" to "ο", "pi" to "π", "varpi" to "ϖ", "rho" to "ρ",
        "varrho" to "ϱ", "sigma" to "σ", "varsigma" to "ς", "tau" to "τ",
        "upsilon" to "υ", "phi" to "φ", "varphi" to "ϕ", "chi" to "χ",
        "psi" to "ψ", "omega" to "ω",
        // Greek uppercase.
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ",
        "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ",
        "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        // Relations.
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥",
        "ne" to "≠", "neq" to "≠", "approx" to "≈", "napprox" to "≉",
        "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅",
        "propto" to "∝", "ll" to "≪", "gg" to "≫", "in" to "∈",
        "notin" to "∉", "ni" to "∋", "subset" to "⊂", "subseteq" to "⊆",
        "supset" to "⊃", "supseteq" to "⊇", "perp" to "⊥", "parallel" to "∥",
        "mid" to "∣", "nmid" to "∤", "models" to "⊨", "vdash" to "⊢",
        "dashv" to "⊣", "prec" to "≺", "succ" to "≻", "preceq" to "⪯",
        // Binary operators.
        "pm" to "±", "mp" to "∓", "times" to "×", "div" to "÷",
        "cdot" to "·", "cdots" to "⋯", "ldots" to "…", "dots" to "…",
        "dotsb" to "…", "dotsc" to "…", "ast" to "∗", "star" to "⋆", "circ" to "∘",
        "bullet" to "∙", "oplus" to "⊕", "ominus" to "⊖", "otimes" to "⊗",
        "oslash" to "⊘", "odot" to "⊙", "cap" to "∩", "cup" to "∪",
        "setminus" to "∖", "smallsetminus" to "∖", "land" to "∧",
        "wedge" to "∧", "lor" to "∨", "vee" to "∨", "neg" to "¬",
        "lnot" to "¬", "sqcup" to "⊔", "sqcap" to "⊓", "uplus" to "⊎",
        // Arrows.
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←",
        "leftrightarrow" to "↔", "Rightarrow" to "⇒", "Leftarrow" to "⇐",
        "Leftrightarrow" to "⇔", "implies" to "⇒", "impliedby" to "⇐",
        "iff" to "⇔", "mapsto" to "↦", "uparrow" to "↑", "downarrow" to "↓",
        "updownarrow" to "↕", "nearrow" to "↗", "searrow" to "↘",
        "rightleftharpoons" to "⇌", "hookrightarrow" to "↪",
        "twoheadrightarrow" to "↠",
        // Miscellaneous symbols.
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "forall" to "∀",
        "exists" to "∃", "nexists" to "∄", "emptyset" to "∅",
        "varnothing" to "∅", "aleph" to "ℵ", "hbar" to "ℏ", "ell" to "ℓ",
        "Re" to "ℜ", "Im" to "ℑ", "angle" to "∠", "triangle" to "△",
        "square" to "□", "blacksquare" to "■", "therefore" to "∴",
        "because" to "∵", "vdots" to "⋮", "ddots" to "⋱", "prime" to "′",
        "degree" to "°", "colon" to ":", "langle" to "⟨", "rangle" to "⟩",
        "lceil" to "⌈", "rceil" to "⌉", "lfloor" to "⌊", "rfloor" to "⌋",
        "lvert" to "|", "rvert" to "|", "lVert" to "‖", "rVert" to "‖",
        "backslash" to "∖"
    )

    internal val BIG_OPS: Map<String, String> = mapOf(
        "sum" to "∑", "prod" to "∏", "coprod" to "∐", "int" to "∫",
        "iint" to "∬", "iiint" to "∭", "oint" to "∮", "bigcup" to "⋃",
        "bigcap" to "⋂", "bigoplus" to "⨁", "bigotimes" to "⨂",
        "bigodot" to "⨀", "bigsqcup" to "⨆", "lim" to "lim", "limsup" to "lim sup",
        "liminf" to "lim inf", "max" to "max", "min" to "min", "sup" to "sup",
        "inf" to "inf", "det" to "det", "gcd" to "gcd", "Pr" to "Pr"
    )

    private val FUNCTIONS: Set<String> = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos",
        "arctan", "sinh", "cosh", "tanh", "coth", "log", "ln", "lg",
        "exp", "ker", "hom", "dim", "deg"
    )

    private val NOOP_COMMANDS: Set<String> = setOf(
        "displaystyle", "textstyle", "scriptstyle", "scriptscriptstyle",
        "limits", "nolimits", "left.", "nonumber", "notag"
    )

    private val INTEGRALS: Set<String> = setOf("∫", "∬", "∭", "∮")

    /** Big operators drawn with limits stacked above and below. */
    internal fun stacksLimits(symbol: String): Boolean =
        symbol !in INTEGRALS && symbol.length <= 3

    // -- entry point --------------------------------------------------------

    fun parse(latex: String): MathFormula {
        val src = latex.trim()
        if (src.isEmpty()) return MathFormula(latex, emptyList())
        if (src.length > MAX_SOURCE) {
            return MathFormula(latex, listOf(MathNode.Text(src, italic = false)), truncated = true)
        }
        return try {
            val reader = Reader(src)
            MathFormula(latex, reader.parseRoot(), reader.truncated)
        } catch (_: Throwable) {
            // Total function: any surprise at all becomes the literal source.
            MathFormula(latex, listOf(MathNode.Text(src, italic = false)), truncated = true)
        }
    }

    // -- block / inline delimiters scanned outside the AST -----------------

    /** A `$$...$$` or `\[...\]` fence found at [start]. */
    internal data class MathBlockScan(
        val latex: String,
        val nextLine: Int,
        val trailing: String?
    )

    /**
     * Recognises a block fence whose opening line is [start]. The fence may
     * open and close on one line or span several; an unclosed fence is not a
     * block (null), so a half-streamed reply keeps showing as plain text.
     */
    internal fun scanMathBlock(lines: List<String>, start: Int): MathBlockScan? {
        val raw = lines.getOrNull(start) ?: return null
        val line = raw.trim()
        if (line.startsWith("$$")) return scanFence(lines, start, line.substring(2), "$$")
        if (line.startsWith("\\[")) return scanFence(lines, start, line.substring(2), "\\]")
        return null
    }

    private fun scanFence(
        lines: List<String>,
        start: Int,
        firstRest: String,
        closer: String
    ): MathBlockScan? {
        val sameLine = firstRest.indexOf(closer)
        if (sameLine >= 0) {
            val latex = firstRest.substring(0, sameLine).trim()
            if (latex.isEmpty()) return null
            return MathBlockScan(
                latex,
                start + 1,
                firstRest.substring(sameLine + closer.length).trim().ifEmpty { null }
            )
        }
        val body = StringBuilder(firstRest)
        var index = start + 1
        while (index < lines.size) {
            val text = lines[index].trim()
            val close = text.indexOf(closer)
            if (close >= 0) {
                body.append('\n').append(text.substring(0, close))
                val latex = body.toString().trim()
                if (latex.isEmpty()) return null
                return MathBlockScan(
                    latex,
                    index + 1,
                    text.substring(close + closer.length).trim().ifEmpty { null }
                )
            }
            body.append('\n').append(lines[index])
            index++
        }
        return null
    }

    /** One recognised inline formula: the LaTeX between the delimiters. */
    internal data class InlineMathMatch(val latex: String, val end: Int)

    private const val MAX_INLINE_MATH = 2000
    private val PURE_PRICE = Regex("^[0-9][0-9.,]*$")

    /**
     * `$...$` at [start], or null when the characters are prose/currency.
     *
     * Currency guards (Pandoc/KaTeX flavoured): the opening dollar may not be
     * followed by whitespace, the closing one may not be preceded by
     * whitespace, a pure price body (`$5$`, `$100.00$`) is not math, and a
     * body with CJK prose but no command is treated as glued currency
     * (`$5和$`). `\$` never opens.
     */
    internal fun inlineDollarAt(text: String, start: Int): InlineMathMatch? {
        if (start >= text.length || text[start] != '$') return null
        val first = start + 1
        if (first >= text.length || text[first].isWhitespace()) return null
        var i = first
        while (i < text.length) {
            val c = text[i]
            if (c == '\n') return null
            if (c == '\\' && i + 1 < text.length) {
                i += 2
                continue
            }
            if (c == '$') {
                if (text[i - 1].isWhitespace()) return null
                // A closing dollar glued to a digit is currency, not a fence
                // (`$5-$10`, `$100~$200`): the would-be body is a price tail.
                if (i + 1 < text.length && text[i + 1].isDigit()) return null
                val latex = text.substring(first, i)
                if (latex.isBlank() || latex.length > MAX_INLINE_MATH) return null
                if (looksLikeCurrency(latex)) return null
                return InlineMathMatch(latex, i + 1)
            }
            i++
        }
        return null
    }

    /** `$$...$$` used inside a paragraph (a glued display formula). */
    internal fun inlineDoubleDollarAt(text: String, start: Int): InlineMathMatch? {
        if (!text.startsWith("$$", start)) return null
        val from = start + 2
        val end = text.indexOf("$$", from)
        if (end <= from) return null
        val latex = text.substring(from, end).trim()
        if (latex.isEmpty() || latex.length > MAX_INLINE_MATH) return null
        return InlineMathMatch(latex, end + 2)
    }

    /** `\(...\)` at [start]. */
    internal fun inlineParenAt(text: String, start: Int): InlineMathMatch? {
        if (!text.startsWith("\\(", start)) return null
        val from = start + 2
        var i = from
        while (i + 1 < text.length) {
            if (text[i] == '\n') return null
            if (text[i] == '\\' && text[i + 1] == ')') {
                val latex = text.substring(from, i)
                if (latex.isEmpty() || latex.length > MAX_INLINE_MATH) return null
                return InlineMathMatch(latex, i + 2)
            }
            i++
        }
        return null
    }

    private fun looksLikeCurrency(latex: String): Boolean {
        val trimmed = latex.trim()
        if (PURE_PRICE.matches(trimmed)) return true
        if (!trimmed.contains('\\') && trimmed.any { it.code in 0x4E00..0x9FFF }) return true
        return false
    }

    // -- reader -------------------------------------------------------------

    private enum class Stop { NONE, BRACE, SQUARE, CELL, RIGHT }

    private class Reader(private val src: String) {
        private var i = 0
        private var used = 0
        var truncated = false
            private set

        fun parseRoot(): List<MathNode> = parseSequence(0, Stop.NONE)

        private fun parseSequence(depth: Int, stop: Stop): List<MathNode> {
            val out = ArrayList<MathNode>()
            if (depth > MAX_DEPTH) {
                // Belt and braces: no caller may recurse past the ceiling.
                // Whatever remains becomes one literal node, flat.
                truncated = true
                if (i < src.length) {
                    out += MathNode.Text(src.substring(i), italic = false)
                    i = src.length
                }
                return out
            }
            while (i < src.length) {
                if (used >= MAX_NODES) {
                    truncated = true
                    out += MathNode.Text(src.substring(i), italic = false)
                    i = src.length
                    break
                }
                val c = src[i]
                if (c.isWhitespace()) {
                    i++
                    continue
                }
                if (stop == Stop.BRACE && c == '}') break
                if (stop == Stop.SQUARE && c == ']') break
                if (stop == Stop.CELL) {
                    if (c == '&') break
                    if (src.startsWith("\\\\", i)) break
                    if (endAt(i)) break
                }
                if (stop == Stop.RIGHT && rightAt(i)) break
                val atom = parseAtom(depth) ?: continue
                val node = attachScripts(atom, depth)
                out += node
            }
            return out
        }

        private fun parseAtom(depth: Int): MathNode? {
            if (i >= src.length) return null
            // Node budget, counted where nodes are born — not only for
            // sequence-level atoms. An argument atom nested inside a command
            // is a node too, and counting only the outer sequence let deep
            // argument trees sail past MAX_NODES.
            if (used >= MAX_NODES) {
                truncated = true
                val rest = src.substring(i)
                i = src.length
                return MathNode.Text(rest, italic = false)
            }
            used++
            val c = src[i]
            return when {
                c == '{' -> {
                    if (depth >= MAX_DEPTH) {
                        truncated = true
                        MathNode.Text(readRawGroup(), italic = false)
                    } else {
                        i++
                        val body = parseSequence(depth + 1, Stop.BRACE)
                        if (i < src.length && src[i] == '}') i++
                        MathNode.Row(body)
                    }
                }
                c == '}' -> {
                    i++
                    MathNode.Text("}", italic = false)
                }
                c == '\\' -> {
                    if (depth >= MAX_DEPTH) {
                        // At the ceiling a command may not recurse: consume
                        // just its name as literal text. Nested \left(,
                        // \begin{...}, \sqrt and friends then flatten into
                        // the enclosing sequence instead of growing the stack.
                        truncated = true
                        i++
                        val name = readCommandName()
                        MathNode.Text("\\$name", italic = false)
                    } else {
                        parseCommand(depth)
                    }
                }
                c == '^' || c == '_' -> {
                    // A script with no base: keep the character visible.
                    i++
                    MathNode.Operator(c.toString())
                }
                c.isDigit() -> {
                    val startAt = i
                    while (i < src.length) {
                        if (src[i].isDigit()) {
                            i++
                        } else if (src[i] == '.' && i + 1 < src.length && src[i + 1].isDigit()) {
                            i++
                        } else {
                            break
                        }
                    }
                    MathNode.Number(src.substring(startAt, i))
                }
                c.isLetter() && c.code < 0x2E80 -> {
                    val startAt = i
                    while (i < src.length && src[i].isLetter() && src[i].code < 0x2E80) i++
                    MathNode.Text(src.substring(startAt, i), italic = true)
                }
                c.isLetter() -> {
                    i++
                    MathNode.Text(c.toString(), italic = false)
                }
                else -> {
                    i++
                    MathNode.Operator(operatorSymbol(c))
                }
            }
        }

        private fun attachScripts(base: MathNode, depth: Int): MathNode {
            var sup: List<MathNode>? = null
            var sub: List<MathNode>? = null
            var scripted = false
            while (true) {
                skipSpaces()
                if (i >= src.length) break
                val c = src[i]
                if (c != '^' && c != '_') break
                i++
                val argument = readArgument(depth)
                scripted = true
                if (c == '^') sup = argument else sub = argument
            }
            if (!scripted) return base
            if (base is MathNode.BigOp) {
                return base.copy(upper = sup ?: base.upper, lower = sub ?: base.lower)
            }
            return MathNode.Script(base, sup = sup, sub = sub)
        }

        private fun readArgument(depth: Int): List<MathNode> {
            skipSpaces()
            if (i >= src.length) return emptyList()
            if (src[i] == '{') {
                if (depth >= MAX_DEPTH) {
                    truncated = true
                    return listOf(MathNode.Text(readRawGroup(), italic = false))
                }
                i++
                val body = parseSequence(depth + 1, Stop.BRACE)
                if (i < src.length && src[i] == '}') i++
                return body
            }
            if (src[i] == '}') return emptyList()
            // A braceless argument is ONE TeX token (audit A10): a digit
            // or letter here must not swallow the run that normal flow
            // merges into a single Number/Text — \frac12 is 1/2 (not
            // "12" over nothing), x^ab is x^a followed by b, and
            // \sqrt12 leaves the 2 outside the root. Commands still
            // consume whole (\frac\alpha\beta), and nested braceless
            // commands still walk down one depth level per command so
            // the depth ceiling and the stack stay bounded.
            val head = src[i]
            if (head.isDigit() || (head.isLetter() && head.code < 0x2E80)) {
                if (used >= MAX_NODES) {
                    truncated = true
                    val rest = src.substring(i)
                    i = src.length
                    return listOf(MathNode.Text(rest, italic = false))
                }
                used++
                i++
                return listOf(
                    if (head.isDigit()) MathNode.Number(head.toString())
                    else MathNode.Text(head.toString(), italic = true)
                )
            }
            val atom = parseAtom(depth + 1) ?: return emptyList()
            return listOf(atom)
        }

        private fun parseCommand(depth: Int): MathNode {
            i++ // backslash
            if (i >= src.length) return MathNode.Text("\\", italic = false)
            val cmd = readCommandName()
            return when (cmd) {
                "frac", "dfrac", "tfrac" -> {
                    val numerator = readArgument(depth)
                    val denominator = readArgument(depth)
                    val style = when (cmd) {
                        "dfrac" -> MathNode.FractionStyle.DISPLAY
                        "tfrac" -> MathNode.FractionStyle.TEXT
                        else -> MathNode.FractionStyle.NORMAL
                    }
                    MathNode.Fraction(numerator, denominator, style)
                }
                "sqrt" -> {
                    skipSpaces()
                    var index: List<MathNode>? = null
                    if (i < src.length && src[i] == '[') {
                        i++
                        index = parseSequence(depth + 1, Stop.SQUARE)
                        if (i < src.length && src[i] == ']') i++
                    }
                    MathNode.Sqrt(index, readArgument(depth))
                }
                "begin" -> parseEnvironment(depth)
                "end" -> {
                    consumeEnd()
                    MathNode.Row(emptyList())
                }
                "left" -> {
                    val left = readDelimiter()
                    val body = parseSequence(depth + 1, Stop.RIGHT)
                    var right = ""
                    if (rightAt(i)) {
                        i += "\\right".length
                        right = readDelimiter()
                    }
                    MathNode.Delimited(left, right, body)
                }
                "right" -> MathNode.Operator(readDelimiter())
                "middle" -> MathNode.Operator(readDelimiter())
                "text" -> MathNode.Styled(
                    MathNode.StyleKind.TEXT, emptyList(), literal = readRawGroup()
                )
                "operatorname" -> {
                    if (i < src.length && src[i] == '*') i++
                    MathNode.Styled(
                        MathNode.StyleKind.OPERATOR, emptyList(), literal = readRawGroup()
                    )
                }
                "mathbb" -> MathNode.Styled(MathNode.StyleKind.BLACKBOARD, readArgument(depth))
                "mathbf", "bm" -> MathNode.Styled(MathNode.StyleKind.BOLD, readArgument(depth))
                "mathrm", "mathsf", "mathtt" ->
                    MathNode.Styled(MathNode.StyleKind.ROMAN, readArgument(depth))
                "mathcal", "mathscr", "mathfrak" ->
                    MathNode.Styled(MathNode.StyleKind.CAL, readArgument(depth))
                "hat", "widehat" -> MathNode.Accent(MathNode.AccentKind.HAT, readArgument(depth))
                "bar" -> MathNode.Accent(MathNode.AccentKind.BAR, readArgument(depth))
                "tilde", "widetilde" -> MathNode.Accent(MathNode.AccentKind.TILDE, readArgument(depth))
                "vec" -> MathNode.Accent(MathNode.AccentKind.VEC, readArgument(depth))
                "dot" -> MathNode.Accent(MathNode.AccentKind.DOT, readArgument(depth))
                "ddot" -> MathNode.Accent(MathNode.AccentKind.DDOT, readArgument(depth))
                "overline" -> MathNode.Accent(MathNode.AccentKind.OVERLINE, readArgument(depth))
                "arg" -> parseArgMax(depth)
                "quad" -> MathNode.Operator("\u2003")
                "qquad" -> MathNode.Operator("\u2003\u2003")
                "," -> MathNode.Operator("\u2009")
                ":" -> MathNode.Operator("\u2005")
                ";" -> MathNode.Operator("\u2005")
                "!" -> MathNode.Operator("")
                " " -> MathNode.Operator("\u2009")
                "\\" -> MathNode.Operator("\u2003")
                "{", "}", "|", "%", "$", "&", "#", "_" -> MathNode.Operator(cmd)
                "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr",
                "biggl", "biggr", "Biggl", "Biggr" ->
                    MathNode.Operator(readDelimiter())
                else -> {
                    val mapped = MATH_SYMBOLS[cmd]
                    when {
                        mapped != null ->
                            if (GREEK_LOWER.contains(cmd)) {
                                MathNode.Text(mapped, italic = true)
                            } else {
                                MathNode.Operator(mapped)
                            }
                        BIG_OPS.containsKey(cmd) -> {
                            skipBigOpModifiers()
                            MathNode.BigOp(BIG_OPS.getValue(cmd))
                        }
                        FUNCTIONS.contains(cmd) -> MathNode.Text(cmd, italic = false)
                        NOOP_COMMANDS.contains(cmd) -> MathNode.Row(emptyList())
                        else -> MathNode.Text("\\$cmd", italic = false)
                    }
                }
            }
        }

        private fun parseArgMax(depth: Int): MathNode {
            val save = i
            skipSpaces()
            val isMax = src.startsWith("\\max", i) && boundaryAfter(i + 4)
            val isMin = src.startsWith("\\min", i) && boundaryAfter(i + 4)
            if (isMax || isMin) {
                i += 4
                skipBigOpModifiers()
                return MathNode.BigOp(if (isMax) "arg max" else "arg min")
            }
            i = save
            return MathNode.Text("arg", italic = false)
        }

        private fun parseEnvironment(depth: Int): MathNode {
            skipSpaces()
            val env = readRawGroup()
            if (env == "array" || env == "tabular" || env == "array*" || env == "tabular*") {
                skipSpaces()
                if (i < src.length && src[i] == '{') readRawGroup() // column spec
            }
            val style = matrixStyle(env)
            if (style == null) {
                val body = parseSequence(depth + 1, Stop.CELL)
                consumeEnd()
                return MathNode.Row(body)
            }
            val rows = mutableListOf<MutableList<List<MathNode>>>()
            var row = mutableListOf<List<MathNode>>()
            var guard = 0
            while (i < src.length && guard++ < MAX_NODES * 2) {
                val cell = parseSequence(depth + 1, Stop.CELL)
                row += cell
                if (i < src.length && src[i] == '&') {
                    i++
                    continue
                }
                if (src.startsWith("\\\\", i)) {
                    i += 2
                    skipRowSpacing()
                    rows += row
                    row = mutableListOf()
                    continue
                }
                if (endAt(i)) {
                    consumeEnd()
                    break
                }
                break
            }
            if (row.isNotEmpty() && !(row.size == 1 && row[0].isEmpty())) rows += row
            while (rows.isNotEmpty() && rows.last().all { it.isEmpty() }) {
                rows.removeAt(rows.size - 1)
            }
            return MathNode.Matrix(rows, style)
        }

        private fun matrixStyle(env: String): MathNode.MatrixStyle? = when (env) {
            "matrix", "array", "tabular" -> MathNode.MatrixStyle.PLAIN
            "pmatrix", "smallmatrix" -> MathNode.MatrixStyle.PAREN
            "bmatrix" -> MathNode.MatrixStyle.BRACKET
            "vmatrix" -> MathNode.MatrixStyle.VBAR
            "cases" -> MathNode.MatrixStyle.CASES
            "aligned", "align", "align*", "gathered", "gather", "gather*",
            "split", "eqnarray", "eqnarray*", "subarray" -> MathNode.MatrixStyle.ALIGNED
            else -> null
        }

        private fun consumeEnd() {
            if (!endAt(i)) return
            i += 4
            skipSpaces()
            if (i < src.length && src[i] == '{') readRawGroup()
        }

        private fun skipRowSpacing() {
            skipSpaces()
            if (i < src.length && src[i] == '[') {
                val end = src.indexOf(']', i + 1)
                if (end > i && end - i <= 32) i = end + 1
            }
        }

        private fun skipBigOpModifiers() {
            while (true) {
                skipSpaces()
                when {
                    src.startsWith("\\limits", i) && boundaryAfter(i + 7) -> i += 7
                    src.startsWith("\\nolimits", i) && boundaryAfter(i + 9) -> i += 9
                    else -> return
                }
            }
        }

        private fun readCommandName(): String {
            if (i >= src.length) return ""
            val c = src[i]
            if (!c.isLetter()) {
                i++
                return c.toString()
            }
            val startAt = i
            while (i < src.length && src[i].isLetter()) i++
            return src.substring(startAt, i)
        }

        /** Reads `{...}` verbatim (nesting aware); a bare token otherwise. */
        private fun readRawGroup(): String {
            skipSpaces()
            if (i >= src.length) return ""
            if (src[i] != '{') {
                val startAt = i
                i++
                return src.substring(startAt, i)
            }
            i++
            val out = StringBuilder()
            var depth = 1
            while (i < src.length) {
                val c = src[i]
                when {
                    c == '\\' && i + 1 < src.length -> {
                        out.append(c).append(src[i + 1])
                        i += 2
                    }
                    c == '{' -> {
                        depth++
                        out.append(c)
                        i++
                    }
                    c == '}' -> {
                        depth--
                        i++
                        if (depth == 0) return out.toString()
                        out.append(c)
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }
            }
            return out.toString()
        }

        private fun readDelimiter(): String {
            skipSpaces()
            if (i >= src.length) return ""
            if (src[i] == '\\') {
                i++
                val name = readCommandName()
                return when (name) {
                    "{" -> "{"
                    "}" -> "}"
                    "|" -> "‖"
                    "lvert", "rvert", "vert" -> "|"
                    "lVert", "rVert", "Vert" -> "‖"
                    "langle" -> "⟨"
                    "rangle" -> "⟩"
                    "lceil" -> "⌈"
                    "rceil" -> "⌉"
                    "lfloor" -> "⌊"
                    "rfloor" -> "⌋"
                    "backslash" -> "∖"
                    "." -> ""
                    else -> MATH_SYMBOLS[name] ?: name
                }
            }
            val c = src[i]
            i++
            return if (c == '.') "" else c.toString()
        }

        private fun skipSpaces() {
            while (i < src.length && src[i].isWhitespace()) i++
        }

        private fun rightAt(pos: Int): Boolean =
            src.startsWith("\\right", pos) && boundaryAfter(pos + 6)

        private fun endAt(pos: Int): Boolean =
            src.startsWith("\\end", pos) && boundaryAfter(pos + 4)

        private fun boundaryAfter(pos: Int): Boolean =
            pos >= src.length || !src[pos].isLetter()

        private fun operatorSymbol(c: Char): String = when (c) {
            '-' -> "−"
            '*' -> "∗"
            '\'' -> "′"
            else -> c.toString()
        }
    }
}
