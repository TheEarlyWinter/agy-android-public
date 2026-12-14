package com.example.agyandroid.compose

import com.example.agyandroid.compose.ui.InlineSpan
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.MarkdownParser
import com.example.agyandroid.compose.ui.MathFormula
import com.example.agyandroid.compose.ui.MathNode
import com.example.agyandroid.compose.ui.MathParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// F9: delimiter scanning and the LaTeX AST. Everything here is pure JVM —
// no Compose runtime, no device, no rendering.
class MathParserTest {

    private fun formula(latex: String): MathFormula = MathParser.parse(latex)

    private fun nodes(latex: String): List<MathNode> = formula(latex).nodes

    private fun spans(text: String): List<InlineSpan> = MarkdownParser.parseInline(text)

    private fun mathSpans(text: String): List<InlineSpan> = spans(text).filter { it.math }

    private fun plain(text: String): String = spans(text).joinToString("") { it.text }

    // -- inline delimiters --------------------------------------------------

    @Test
    fun aDollarFormulaInsideProseIsExtracted() {
        val found = mathSpans("能量公式 \$E = mc^2\$ 很简单")
        assertEquals(listOf("E = mc^2"), found.map { it.text })
        assertEquals("能量公式 E = mc^2 很简单", plain("能量公式 \$E = mc^2\$ 很简单"))
    }

    @Test
    fun aParenFormulaInsideProseIsExtracted() {
        val found = mathSpans("设 \\(a+b\\) 为和")
        assertEquals(listOf("a+b"), found.map { it.text })
        assertEquals("设 a+b 为和", plain("设 \\(a+b\\) 为和"))
    }

    @Test
    fun aGluedDoubleDollarFormulaStillParsesAsMath() {
        val text = "公式\$\$x^2\$\$就这样"
        assertEquals(listOf("x^2"), mathSpans(text).map { it.text })
        assertEquals("公式x^2就这样", plain(text))
    }

    // -- currency guards ----------------------------------------------------

    @Test
    fun aSinglePriceIsNeverMath() {
        val text = "这本书 \$100"
        assertTrue(mathSpans(text).isEmpty())
        assertEquals(text, plain(text))
    }

    @Test
    fun twoPricesAreNeverMath() {
        val text = "\$5 and \$10"
        assertTrue(mathSpans(text).isEmpty())
        assertEquals(text, plain(text))
    }

    @Test
    fun aPureNumberBetweenDollarsIsTreatedAsCurrency() {
        assertTrue(mathSpans("\$5\$").isEmpty())
        assertTrue(mathSpans("\$12.50\$").isEmpty())
    }

    @Test
    fun aClosingDollarGluedToADigitIsCurrencyNotMath() {
        // F9: the closing fence may not be followed immediately by a digit,
        // or price ranges split into a bogus formula (`$5-$10`).
        assertTrue(mathSpans("\$5-\$10").isEmpty())
        assertTrue(mathSpans("\$100~\$200").isEmpty())
        assertNull(MathParser.inlineDollarAt("\$5-\$10", 0))
    }

    @Test
    fun chineseProseGluedBetweenDollarsIsNotMath() {
        assertTrue(mathSpans("总共\$5和\$10元").isEmpty())
    }

    @Test
    fun anEscapedDollarIsLiteral() {
        val text = "价格 \\\$100"
        assertTrue(mathSpans(text).isEmpty())
        assertEquals("价格 \$100", plain(text))
    }

    @Test
    fun aFormulaPaddedWithSpacesIsNotMath() {
        assertTrue(mathSpans("\$ x^2 \$").isEmpty())
    }

    // -- code immunity ------------------------------------------------------

    @Test
    fun anInlineCodeSpanKeepsItsDollars() {
        val found = spans("看 `\$x\$` 这个")
        val code = found.single { it.code }
        assertEquals("\$x\$", code.text)
        assertFalse(code.math)
        assertTrue(found.none { it.math })
    }

    @Test
    fun aFencedCodeBlockKeepsItsDollars() {
        val blocks = MarkdownParser.parse("```\n\$x\$ and \$\$y\$\$\n```")
        val code = blocks.filterIsInstance<MarkdownBlock.CodeBlock>().single()
        assertTrue(code.code.contains("\$x\$"))
        assertTrue(blocks.none { it is MarkdownBlock.MathBlock })
    }

    // -- block fences -------------------------------------------------------

    @Test
    fun aDollarFenceBecomesAMathBlock() {
        val blocks = MarkdownParser.parse("\$\$\n\\frac{a}{b}\n\$\$")
        val math = blocks.filterIsInstance<MarkdownBlock.MathBlock>().single()
        assertEquals("\\frac{a}{b}", math.latex)
    }

    @Test
    fun aSingleLineDollarFenceBecomesAMathBlock() {
        val blocks = MarkdownParser.parse("\$\$\\frac{1}{2}\$\$")
        val math = blocks.filterIsInstance<MarkdownBlock.MathBlock>().single()
        assertEquals("\\frac{1}{2}", math.latex)
    }

    @Test
    fun aBracketFenceBecomesAMathBlock() {
        val blocks = MarkdownParser.parse("\\[\nx^2\n\\]")
        val math = blocks.filterIsInstance<MarkdownBlock.MathBlock>().single()
        assertEquals("x^2", math.latex)
    }

    @Test
    fun textAfterAClosingFenceStartsANewParagraph() {
        val blocks = MarkdownParser.parse("\$\$\nx\n\$\$ 后面的文字")
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.MathBlock>().size)
        val paragraph = blocks.filterIsInstance<MarkdownBlock.Paragraph>().single()
        assertEquals("后面的文字", paragraph.spans.joinToString("") { it.text })
    }

    @Test
    fun anUnclosedFenceStaysPlainText() {
        val blocks = MarkdownParser.parse("\$\$\nnot closed")
        assertTrue(blocks.none { it is MarkdownBlock.MathBlock })
        assertTrue(blocks.filterIsInstance<MarkdownBlock.Paragraph>().isNotEmpty())
    }

    @Test
    fun anUnclosedBracketFenceStaysPlainText() {
        val blocks = MarkdownParser.parse("\\[\nx^2")
        assertTrue(blocks.none { it is MarkdownBlock.MathBlock })
    }

    // -- links keep working around math (F1 regression) ---------------------

    @Test
    fun mathAndLinksCoexistInOneParagraph() {
        val found = spans("看 \$x^2\$ 和 [文档](https://example.com)")
        assertEquals(listOf("x^2"), found.filter { it.math }.map { it.text })
        assertEquals(listOf("https://example.com"), found.filter { !it.math }.mapNotNull { it.link })
    }

    // -- AST shape ----------------------------------------------------------

    @Test
    fun aFractionHasNumeratorAndDenominator() {
        val fraction = nodes("\\frac{a}{b}").single()
        assertTrue(fraction is MathNode.Fraction)
        fraction as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Text("a", italic = true)), fraction.numerator)
        assertEquals(listOf<MathNode>(MathNode.Text("b", italic = true)), fraction.denominator)
    }

    @Test
    fun fractionsNest() {
        val outer = nodes("\\frac{\\frac{a}{b}}{c}").single() as MathNode.Fraction
        val inner = outer.numerator.single()
        assertTrue(inner is MathNode.Fraction)
        assertEquals(MathNode.Text("a", italic = true), (inner as MathNode.Fraction).numerator.single())
    }

    @Test
    fun aRootCarriesItsIndex() {
        val sqrt = nodes("\\sqrt[3]{x}").single() as MathNode.Sqrt
        assertEquals(listOf<MathNode>(MathNode.Number("3")), sqrt.index)
        assertEquals(listOf<MathNode>(MathNode.Text("x", italic = true)), sqrt.radicand)
    }

    // -- A10: braceless arguments are single TeX tokens ---------------------
    // \frac12 is 1/2 (not 12 over nothing), \frac ab is a/b, x^ab is x^a
    // followed by b. Normal flow still merges runs into one Number/Text;
    // only argument position is single-token.

    @Test
    fun bracelessFractionConsumesSingleDigit() {
        val fraction = nodes("\\frac12").single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Number("1")), fraction.numerator)
        assertEquals(listOf<MathNode>(MathNode.Number("2")), fraction.denominator)
    }

    @Test
    fun bracelessFractionConsumesSingleLetter() {
        val fraction = nodes("\\frac ab").single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Text("a", italic = true)), fraction.numerator)
        assertEquals(listOf<MathNode>(MathNode.Text("b", italic = true)), fraction.denominator)
    }

    @Test
    fun bracelessSuperscriptConsumesSingleToken() {
        val parsed = nodes("x^ab")
        assertEquals(2, parsed.size)
        val script = parsed[0] as MathNode.Script
        assertEquals(listOf<MathNode>(MathNode.Text("a", italic = true)), script.sup)
        assertEquals(MathNode.Text("b", italic = true), parsed[1])
    }

    @Test
    fun bracelessSubscriptConsumesSingleToken() {
        val parsed = nodes("x_12")
        assertEquals(2, parsed.size)
        val script = parsed[0] as MathNode.Script
        assertEquals(listOf<MathNode>(MathNode.Number("1")), script.sub)
        assertEquals(MathNode.Number("2"), parsed[1])
    }

    @Test
    fun bracedArgumentsRemainGrouped() {
        val fraction = nodes("\\frac{12}{34}").single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Number("12")), fraction.numerator)
        assertEquals(listOf<MathNode>(MathNode.Number("34")), fraction.denominator)
        val script = nodes("x^{12}").single() as MathNode.Script
        assertEquals(listOf<MathNode>(MathNode.Number("12")), script.sup)
    }

    @Test
    fun bracelessCommandConsumesWholeCommand() {
        // Greek commands are Text nodes in this parser (see GREEK_LOWER
        // handling); the point here is whole-command consumption.
        val fraction = nodes("\\frac\\alpha\\beta").single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Text("α", italic = true)), fraction.numerator)
        assertEquals(listOf<MathNode>(MathNode.Text("β", italic = true)), fraction.denominator)
    }

    @Test
    fun deepBracelessCommandsRemainBounded() {
        // Braceless nesting still recurses through commands (bounded by
        // MAX_DEPTH) and keeps single-token leaves.
        val outer = nodes("\\frac\\frac12").single() as MathNode.Fraction
        val inner = outer.numerator.single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Number("1")), inner.numerator)
        assertEquals(listOf<MathNode>(MathNode.Number("2")), inner.denominator)
    }

    @Test
    fun aSumCarriesBothLimits() {
        val sum = nodes("\\sum_{i=1}^{n} x_i^2").first() as MathNode.BigOp
        assertEquals("∑", sum.symbol)
        assertEquals(3, sum.lower?.size)
        assertEquals(listOf<MathNode>(MathNode.Text("n", italic = true)), sum.upper)
    }

    @Test
    fun anIntegralCarriesItsLimits() {
        val integral = nodes("\\int_0^\\infty e^{-x^2}\\,dx").first() as MathNode.BigOp
        assertEquals("∫", integral.symbol)
        assertEquals(listOf<MathNode>(MathNode.Number("0")), integral.lower)
        assertEquals(listOf<MathNode>(MathNode.Operator("∞")), integral.upper)
    }

    @Test
    fun aPMatrixHasRowsAndCells() {
        val matrix = nodes("\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}").single()
        assertTrue(matrix is MathNode.Matrix)
        matrix as MathNode.Matrix
        assertEquals(MathNode.MatrixStyle.PAREN, matrix.style)
        assertEquals(2, matrix.rows.size)
        assertEquals(2, matrix.rows[0].size)
        assertEquals(listOf<MathNode>(MathNode.Text("d", italic = true)), matrix.rows[1][1])
    }

    @Test
    fun aCasesEnvironmentHasItsOwnStyle() {
        val matrix = nodes("\\begin{cases} 1 & x > 0 \\\\ 0 & x \\le 0 \\end{cases}").single()
        matrix as MathNode.Matrix
        assertEquals(MathNode.MatrixStyle.CASES, matrix.style)
        assertEquals(2, matrix.rows.size)
    }

    @Test
    fun blackboardRCarriesADegree() {
        val script = nodes("\\mathbb{R}^d").single() as MathNode.Script
        val styled = script.base as MathNode.Styled
        assertEquals(MathNode.StyleKind.BLACKBOARD, styled.kind)
        assertEquals(MathNode.Text("R", italic = true), styled.body.single())
        assertEquals(listOf<MathNode>(MathNode.Text("d", italic = true)), script.sup)
    }

    @Test
    fun leftRightBecomesADelimitedNode() {
        val delimited = nodes("\\left(\\frac{a}{b}\\right)").single() as MathNode.Delimited
        assertEquals("(", delimited.left)
        assertEquals(")", delimited.right)
        assertTrue(delimited.body.single() is MathNode.Fraction)
    }

    @Test
    fun anEscapedBraceDelimiterSurvives() {
        val delimited = nodes("\\left\\{ x \\right\\}").single() as MathNode.Delimited
        assertEquals("{", delimited.left)
        assertEquals("}", delimited.right)
    }

    @Test
    fun textKeepsItsLiteralSpaces() {
        val styled = nodes("\\text{hello world}").single() as MathNode.Styled
        assertEquals(MathNode.StyleKind.TEXT, styled.kind)
        assertEquals("hello world", styled.literal)
    }

    @Test
    fun operatorNameKeepsItsLiteral() {
        val styled = nodes("\\operatorname{arg max}").single() as MathNode.Styled
        assertEquals(MathNode.StyleKind.OPERATOR, styled.kind)
        assertEquals("arg max", styled.literal)
    }

    @Test
    fun greekAndSymbolsResolve() {
        val list = nodes("\\alpha \\le \\beta")
        assertEquals(MathNode.Text("α", italic = true), list[0])
        assertEquals(MathNode.Operator("≤"), list[1])
        assertEquals(MathNode.Text("β", italic = true), list[2])
    }

    @Test
    fun anUnknownCommandFallsBackToItsSource() {
        val text = nodes("\\foobar").single() as MathNode.Text
        assertEquals("\\foobar", text.value)
        assertFalse(text.italic)
    }

    @Test
    fun anEscapedPercentStaysVisible() {
        assertEquals(MathNode.Operator("%"), nodes("\\%").single())
    }

    // -- hostile input ------------------------------------------------------

    @Test
    fun anUnclosedBraceDoesNotCrash() {
        val parsed = formula("\\frac{1}{")
        val fraction = parsed.nodes.single() as MathNode.Fraction
        assertEquals(listOf<MathNode>(MathNode.Number("1")), fraction.numerator)
        assertTrue(fraction.denominator.isEmpty())
    }

    @Test
    fun aHundredNestedFractionsTerminateQuickly() {
        val latex = "\\frac{".repeat(100) + "1" + "}{1}".repeat(100)
        val started = System.nanoTime()
        val parsed = MathParser.parse(latex)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("parse took ${elapsedMs}ms", elapsedMs < 500)
        assertTrue("depth budget must trip", parsed.truncated)
    }

    @Test
    fun bracelessDeepNestingStillTripsTheDepthBudget() {
        // F9: \sqrt\sqrt…, \frac\frac…, \left(\left(… and nested environments
        // recurse with no braces at all — the depth ceiling must trip and
        // the parse must finish fast instead of overflowing the stack.
        val cases = listOf(
            "\\sqrt".repeat(200) + "x",
            "\\frac".repeat(100) + "1" + "1".repeat(100),
            "\\left(".repeat(200) + "x" + "\\right)".repeat(200),
            "\\begin{pmatrix}".repeat(60) + "x" + "\\end{pmatrix}".repeat(60),
            "\\hat".repeat(200) + "x"
        )
        for (latex in cases) {
            val started = System.nanoTime()
            val parsed = MathParser.parse(latex)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("parse took ${elapsedMs}ms for ${latex.take(24)}", elapsedMs < 500)
            assertTrue("depth budget must trip for ${latex.take(24)}", parsed.truncated)
        }
    }

    @Test
    fun theNodeBudgetIsEnforced() {
        val parsed = MathParser.parse("1+".repeat(600))
        assertTrue(parsed.truncated)
        assertTrue("nodes=${parsed.nodes.size}", parsed.nodes.size <= MathParser.MAX_NODES + 1)
    }

    @Test
    fun bracelessSingleTokenArgumentsCountAgainstNodeBudget() {
        val parsed = MathParser.parse("\\frac12".repeat(250))
        assertTrue("braceless args must trip MAX_NODES budget", parsed.truncated)
    }

    @Test
    fun anOverlongSourceFallsBack() {
        val parsed = MathParser.parse("x".repeat(5000))
        assertTrue(parsed.truncated)
        assertEquals(1, parsed.nodes.size)
    }

    @Test
    fun anEmptyFormulaIsEmptyAndSafe() {
        assertEquals(emptyList<MathNode>(), MathParser.parse("   ").nodes)
        assertFalse(MathParser.parse("   ").truncated)
    }

    @Test
    fun aStrayClosingBraceIsLiteralText() {
        val text = nodes("a}").last()
        assertEquals(MathNode.Text("}", italic = false), text)
    }

    @Test
    fun inlineScannersRejectWhatTheyShould() {
        assertNull(MathParser.inlineDollarAt("\$100", 0))
        assertNull(MathParser.inlineDollarAt("\$ x\$", 0))
        assertNotNull(MathParser.inlineDollarAt("\$x\$", 0))
        assertNull(MathParser.inlineParenAt("\\(", 0))
        assertNotNull(MathParser.inlineParenAt("\\(x\\)", 0))
        assertNull(MathParser.inlineDoubleDollarAt("\$\$", 0))
    }
}
