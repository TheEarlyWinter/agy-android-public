package com.example.agyandroid.compose.ui

// F9: the immutable LaTeX math AST.
//
// Deliberately free of Compose and Android types so the parser and every
// geometry helper can be exercised on the JVM. A parsed formula is always
// a List<MathNode> (an implied top-level Row); nodes are never mutated.

sealed interface MathNode {
    data class Row(val children: List<MathNode>) : MathNode

    /** A run of glyphs. Variables are italic; text and operators upright. */
    data class Text(
        val value: String,
        val italic: Boolean = false,
        val bold: Boolean = false
    ) : MathNode

    data class Number(val value: String) : MathNode

    data class Operator(val symbol: String) : MathNode

    enum class FractionStyle { NORMAL, DISPLAY, TEXT }

    data class Fraction(
        val numerator: List<MathNode>,
        val denominator: List<MathNode>,
        val style: FractionStyle = FractionStyle.NORMAL
    ) : MathNode

    data class Sqrt(
        val index: List<MathNode>?,
        val radicand: List<MathNode>
    ) : MathNode

    data class Script(
        val base: MathNode,
        val sup: List<MathNode>? = null,
        val sub: List<MathNode>? = null
    ) : MathNode

    data class BigOp(
        val symbol: String,
        val lower: List<MathNode>? = null,
        val upper: List<MathNode>? = null
    ) : MathNode

    data class Delimited(
        val left: String,
        val right: String,
        val body: List<MathNode>
    ) : MathNode

    enum class MatrixStyle { PLAIN, PAREN, BRACKET, VBAR, CASES, ALIGNED }

    data class Matrix(
        val rows: List<List<List<MathNode>>>,
        val style: MatrixStyle
    ) : MathNode

    enum class AccentKind { HAT, BAR, TILDE, VEC, DOT, DDOT, OVERLINE }

    data class Accent(
        val kind: AccentKind,
        val body: List<MathNode>
    ) : MathNode

    enum class StyleKind { BLACKBOARD, BOLD, ROMAN, CAL, TEXT, OPERATOR }

    data class Styled(
        val kind: StyleKind,
        val body: List<MathNode>,
        val literal: String? = null
    ) : MathNode
}

/**
 * [truncated] means the parser hit its depth or node budget (or refused an
 * over-long source): the renderer then shows the raw LaTeX instead of a
 * half-built layout. Parsing never throws.
 */
data class MathFormula(
    val latex: String,
    val nodes: List<MathNode>,
    val truncated: Boolean = false
)
