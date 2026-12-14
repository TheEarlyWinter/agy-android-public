package com.example.agyandroid.compose

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import com.example.agyandroid.compose.ui.InlineSpan
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.MarkdownParser
import com.example.agyandroid.compose.ui.MathNode
import com.example.agyandroid.compose.ui.MathParser
import com.example.agyandroid.compose.ui.annotated
import com.example.agyandroid.compose.ui.blackboardChar
import com.example.agyandroid.compose.ui.blackboardText
import com.example.agyandroid.compose.ui.bracePolyline
import com.example.agyandroid.compose.ui.flattenInlineMath
import com.example.agyandroid.compose.ui.mathFontSp
import com.example.agyandroid.compose.ui.matrixBracketWidth
import com.example.agyandroid.compose.ui.paletteFor
import com.example.agyandroid.compose.ui.parenPolyline
import com.example.agyandroid.compose.ui.radicalPolyline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

// F9: the pure parts of the renderer — nesting font steps, inline run
// flattening, radical/bracket geometry — plus a runtime sweep proving the
// symbol tables never leak a codepoint into the static gate's banned blocks.
class MathCasesTest {

    private fun runs(latex: String) = flattenInlineMath(MathParser.parse(latex).nodes)

    private fun runText(latex: String) = runs(latex).joinToString("") { it.text }

    // -- typography maths ---------------------------------------------------

    @Test
    fun theFontShrinksPerLevelAndNeverGoesBelowEleven() {
        assertEquals(20f, mathFontSp(20f, 0f), 0.001f)
        assertTrue(mathFontSp(20f, 1f) < 20f)
        assertTrue(mathFontSp(20f, 1f) > 11f)
        assertEquals(11f, mathFontSp(20f, 10f), 0.001f)
        assertEquals(11f, mathFontSp(9f, 0f), 0.001f)
    }

    @Test
    fun matrixBracketWidthIsClamped() {
        assertEquals(5f, matrixBracketWidth(1f), 0.001f)
        assertEquals(22f, matrixBracketWidth(1000f), 0.001f)
    }

    // -- inline flattening --------------------------------------------------

    @Test
    fun aScriptBecomesAHigherRun() {
        val list = runs("E = mc^2")
        val sup = list.single { it.script == 1 }
        assertEquals("2", sup.text)
        val e = list.first { it.text == "E" }
        assertTrue("variables stay italic", e.italic)
        assertTrue("digits stay upright", !sup.italic)
    }

    @Test
    fun aSubscriptBecomesALowerRun() {
        val sub = runs("x_i").single { it.script == -1 }
        assertEquals("i", sub.text)
        assertTrue(sub.italic)
    }

    @Test
    fun aSimpleFractionFlattensToOneSlash() {
        assertEquals("a/b", runText("\\frac{a}{b}"))
    }

    @Test
    fun aCompoundFractionOperandGetsParentheses() {
        assertEquals("(a+b)/2", runText("\\frac{a+b}{2}"))
    }

    @Test
    fun aRootFlattensWithTheRadicalSign() {
        assertEquals("√x", runText("\\sqrt{x}"))
        assertEquals("√(x+1)", runText("\\sqrt{x+1}"))
    }

    @Test
    fun aMatrixFlattensToASingleLine() {
        assertEquals("(a b; c d)", runText("\\begin{pmatrix}a & b \\\\ c & d\\end{pmatrix}"))
    }

    @Test
    fun aRootIndexSurvivesInlineFlattening() {
        // F9: \sqrt[3]{x} must not drop the 3 — it rides as a raised run.
        assertEquals("3√x", runText("\\sqrt[3]{x}"))
        assertEquals("3", runs("\\sqrt[3]{x}").single { it.script == 1 }.text)
        assertEquals("√x", runText("\\sqrt{x}"))
    }

    @Test
    fun blackboardLettersMapToRealGlyphs() {
        assertEquals('ℝ', blackboardChar('R'))
        assertEquals('ℤ', blackboardChar('Z'))
        assertEquals("𝔼", blackboardText('E'))
        assertEquals(null, blackboardChar('X'))
        assertTrue(runText("\\mathbb{R}^d").contains("ℝ"))
        assertTrue(runText("\\mathbb{E}").contains("𝔼"))
    }

    @Test
    fun anAccentAppendsACombiningMark() {
        val last = runs("\\hat{x}").last()
        assertTrue(last.text.endsWith("\u0302"))
    }

    @Test
    fun aBigOperatorKeepsItsLimitsAsScripts() {
        val list = runs("\\sum_{i=1}^{n}")
        assertTrue(list.any { it.script == 1 })
        assertTrue(list.any { it.script == -1 })
    }

    // -- canvas geometry ----------------------------------------------------

    @Test
    fun theRadicalOutlineStaysInsideItsBox() {
        val w = 40f
        val h = 20f
        val points = radicalPolyline(w, h, 12f)
        assertEquals(8, points.size)
        assertEquals(0f, points[0], 0.001f)
        var index = 0
        while (index < points.size) {
            val x = points[index]
            val y = points[index + 1]
            assertTrue("x=$x", x >= 0f && x <= w)
            assertTrue("y=$y", y >= 0f && y <= h)
            index += 2
        }
        // The overline runs from the apex to the right edge.
        assertEquals(w, points[6], 0.001f)
        assertEquals(h * 0.04f, points[7], 0.001f)
    }

    @Test
    fun aParenthesisBulgesTowardTheContent() {
        val left = parenPolyline(10f, 100f, left = true)
        assertEquals(10f, left[0], 0.001f)
        assertEquals(0f, left[1], 0.001f)
        assertEquals(10f, left[left.size - 2], 0.001f)
        assertEquals(100f, left[left.size - 1], 0.001f)
        var minX = Float.MAX_VALUE
        var i = 0
        while (i < left.size) {
            minX = minOf(minX, left[i])
            i += 2
        }
        assertTrue("left paren must bow left, minX=$minX", minX < 5f)

        val right = parenPolyline(10f, 100f, left = false)
        assertEquals(0f, right[0], 0.001f)
        var maxX = Float.MIN_VALUE
        i = 0
        while (i < right.size) {
            maxX = maxOf(maxX, right[i])
            i += 2
        }
        assertTrue("right paren must bow right, maxX=$maxX", maxX > 5f)
    }

    @Test
    fun aCasesBraceStartsWideAndEndsWideWithACuspOnTheLeft() {
        val points = bracePolyline(12f, 80f)
        assertEquals((10 * 2 + 1) * 2, points.size)
        assertEquals(12f, points[0], 0.001f)
        assertEquals(0f, points[1], 0.001f)
        assertEquals(12f, points[points.size - 2], 0.001f)
        assertEquals(80f, points[points.size - 1], 0.001f)
        var minX = Float.MAX_VALUE
        var i = 2
        while (i + 1 < points.size) {
            minX = minOf(minX, points[i])
            i += 2
        }
        assertTrue("the cusp reaches the left edge, minX=$minX", minX < 1f)
    }

    // -- the static gate, re-checked at runtime -----------------------------

    @Test
    fun noSymbolValueLeaksIntoTheBannedCodepointBlocks() {
        fun check(text: String) {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val banned = cp in 0x2600..0x27BF || cp in 0x1F300..0x1FAFF
                assertFalse("banned U+%04X in %s".format(cp, text), banned)
                i += Character.charCount(cp)
            }
        }
        for (value in MathParser.MATH_SYMBOLS.values) check(value)
        for (value in MathParser.BIG_OPS.values) check(value)
        for (name in MathParser.GREEK_LOWER) check(MathParser.MATH_SYMBOLS[name] ?: "")
        for (sample in listOf(
            "\\alpha + \\beta \\le \\infty \\to \\partial \\nabla",
            "\\sum_{i=1}^{n} x_i^2 \\int_0^\\infty e^{-x^2}",
            "\\begin{pmatrix}a & b \\\\ c & d\\end{pmatrix}",
            "\\begin{cases} 1 & x > 0 \\\\ 0 & x \\le 0\\end{cases}",
            "\\hat{x} + \\vec{v} + \\bar{y}",
            "\\mathbb{R}^d \\subset \\mathbb{C}"
        )) {
            for (run in runs(sample)) check(run.text)
        }
    }

    // -- annotated() integration -------------------------------------------

    @Test
    fun annotatedRendersMathWithScriptsAndSerifItalics() {
        val text = annotated(
            listOf(InlineSpan("E = mc^2", math = true)),
            paletteFor("", false)
        ) { }
        // Math mode drops source spaces and the caret, exactly as TeX sets them.
        assertEquals("E=mc2", text.text)
        assertTrue(
            "a superscript baseline shift must reach the AnnotatedString",
            text.spanStyles.any { it.item.baselineShift == BaselineShift.Superscript }
        )
        assertTrue(
            "variables must render italic",
            text.spanStyles.any { it.item.fontStyle == FontStyle.Italic }
        )
        assertTrue(
            "scripts must shrink below the 15.5sp body size",
            text.spanStyles.any { it.item.fontSize.value < 15.5f }
        )
    }

    @Test
    fun annotatedKeepsPlainProseUnchanged() {
        val text = annotated(listOf(InlineSpan("纯文本")), paletteFor("", false)) { }
        assertEquals("纯文本", text.text)
        assertTrue(text.spanStyles.none { it.item.baselineShift != null })
    }

    @Test
    fun anEmptyFormulaRendersNothing() {
        assertEquals(emptyList<Any>(), runs(""))
        assertNotNull(MathParser.parse(""))
    }

    @Test
    fun aHeadingRendersItsInlineMathBoldAtHeadingSize() {
        // F9: headings render through annotated() too — inline formulas in a
        // title flatten (root index and all) instead of leaking LaTeX source.
        val heading = MarkdownParser.parse("# 公式 \$\\sqrt[3]{x}\$ 与 \$\\mathbb{E}\$")
            .filterIsInstance<MarkdownBlock.Heading>().single()
        assertTrue(heading.spans.any { it.math })
        val text = annotated(
            heading.spans, paletteFor("", false),
            baseSizeSp = 20f, forceBold = true
        ) { }
        assertTrue(text.text.contains("3√x"))
        assertTrue(text.text.contains("𝔼"))
        assertFalse(text.text.contains("\\sqrt"))
        assertTrue("heading runs stay bold", text.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(
            "heading runs take the heading size",
            text.spanStyles.any { it.item.fontSize.value > 15.5f }
        )
    }

    @Test
    fun aMatrixNodeSurvivesTheParserBudget() {
        val parsed = MathParser.parse("\\begin{matrix}" + "1 & ".repeat(300) + "1\\end{matrix}")
        assertTrue(parsed.nodes.single() is MathNode.Matrix)
    }
}
