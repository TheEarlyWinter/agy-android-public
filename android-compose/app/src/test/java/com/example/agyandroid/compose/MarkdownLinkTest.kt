package com.example.agyandroid.compose

import androidx.compose.ui.text.LinkAnnotation
import com.example.agyandroid.compose.ui.InlineSpan
import com.example.agyandroid.compose.ui.LINK_COPIED_PREFIX
import com.example.agyandroid.compose.ui.LINK_REFUSED_NOTE
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.MarkdownLinkAction
import com.example.agyandroid.compose.ui.MarkdownParser
import com.example.agyandroid.compose.ui.annotated
import com.example.agyandroid.compose.ui.bareLinkAt
import com.example.agyandroid.compose.ui.classifyMarkdownLink
import com.example.agyandroid.compose.ui.paletteFor
import com.example.agyandroid.compose.ui.trimBareUrlEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// F1: markdown links are tappable, and only http / https / mailto may leave
// the app. The parse side is pure (MarkdownParser.parseInline) and so is the
// security verdict (classifyMarkdownLink), so all of it is checked here on
// the JVM — no device, no Intent ever fired.
class MarkdownLinkTest {

    private fun links(spans: List<InlineSpan>): List<String> =
        spans.mapNotNull { it.link }

    private fun joined(spans: List<InlineSpan>): String = spans.joinToString("") { it.text }

    // -- markdown links keep working ---------------------------------------

    @Test
    fun aMarkdownLinkKeepsItsLabelAndTarget() {
        val spans = MarkdownParser.parseInline("看这个 [官方文档](https://example.com/docs) 就够了")
        val link = spans.single { it.link != null }
        assertEquals("官方文档", link.text)
        assertEquals("https://example.com/docs", link.link)
        assertEquals("看这个 官方文档 就够了", joined(spans))
    }

    @Test
    fun aMarkdownLinkInsideAnotherInlineStyleStillCarriesItsTarget() {
        val spans = MarkdownParser.parseInline("**看 [文档](https://example.com)**")
        val link = spans.single { it.link != null }
        assertEquals("https://example.com", link.link)
        assertTrue("bold survives the link", link.bold)
    }

    // -- bare URLs ---------------------------------------------------------

    @Test
    fun aBareHttpsUrlBecomesALink() {
        val spans = MarkdownParser.parseInline("https://example.com/a?b=1")
        assertEquals(listOf("https://example.com/a?b=1"), links(spans))
        assertEquals("https://example.com/a?b=1", joined(spans))
    }

    @Test
    fun aBareHttpUrlInsideASentenceIsSlicedOut() {
        val spans = MarkdownParser.parseInline("看 http://example.com/x 这里就行")
        assertEquals(listOf("http://example.com/x"), links(spans))
        assertEquals("看 http://example.com/x 这里就行", joined(spans))
    }

    @Test
    fun chineseProseGluedToTheUrlIsNotSwallowed() {
        val spans = MarkdownParser.parseInline("看https://example.com就行")
        assertEquals(listOf("https://example.com"), links(spans))
        assertEquals("看https://example.com就行", joined(spans))
    }

    @Test
    fun trailingChinesePunctuationIsNotPartOfTheUrl() {
        val spans = MarkdownParser.parseInline("地址是 https://example.com，记住；然后 https://a.cn。")
        assertEquals(listOf("https://example.com", "https://a.cn"), links(spans))
        assertTrue("the full stop stays prose", joined(spans).endsWith("。"))
    }

    @Test
    fun aTrailingAsciiFullStopIsTrimmed() {
        val spans = MarkdownParser.parseInline("see https://example.com.")
        assertEquals(listOf("https://example.com"), links(spans))
        assertEquals("see https://example.com.", joined(spans))
    }

    @Test
    fun aBalancedWikipediaParenthesisSurvivesButAnUnbalancedOneIsTrimmed() {
        val wiki = "https://en.wikipedia.org/wiki/Kotlin_(programming_language)"
        assertEquals(wiki, trimBareUrlEnd(wiki))
        assertEquals(wiki, trimBareUrlEnd("$wiki..."))
        val chinese = "(见 $wiki)"
        assertEquals(wiki, bareLinkAt(chinese, chinese.indexOf("https")))
        // One closing paren belongs to the sentence, not to the URL.
        assertEquals("https://example.com/a(b)", trimBareUrlEnd("https://example.com/a(b)"))
        assertEquals("https://example.com/a(b)", trimBareUrlEnd("https://example.com/a(b))"))
        assertEquals("https://example.com/a", bareLinkAt("(see https://example.com/a)", 5))
    }

    @Test
    fun aUrlInsideInlineCodeIsNeverLinked() {
        val spans = MarkdownParser.parseInline("`https://example.com` 和 https://a.cn")
        val code = spans.single { it.code }
        assertNull("a code span stays literal", code.link)
        assertEquals("https://example.com", code.text)
        assertEquals(listOf("https://a.cn"), links(spans))
        // Bare URLs inside a fenced block are not parsed at all.
        val blocks = MarkdownParser.parse("```\ncurl https://example.com\n```")
        val fenced = blocks.filterIsInstance<MarkdownBlock.CodeBlock>().single()
        assertEquals("curl https://example.com", fenced.code)
    }

    @Test
    fun aSchemeWithNoDestinationStaysPlainText() {
        for (raw in listOf("https://", "http://", "https://  尾")) {
            val spans = MarkdownParser.parseInline(raw)
            assertTrue("$raw must stay prose", links(spans).isEmpty())
            assertEquals(raw, joined(spans))
        }
    }

    @Test
    fun anUppercaseSchemeIsStillABareUrl() {
        val spans = MarkdownParser.parseInline("HTTPS://EXAMPLE.COM/x")
        assertEquals(listOf("HTTPS://EXAMPLE.COM/x"), links(spans))
    }

    // -- the verdict -------------------------------------------------------

    @Test
    fun httpHttpsAndMailtoOpenExternally() {
        for (raw in listOf(
            "https://example.com",
            "http://example.com/a?b=1",
            "mailto:someone@example.com"
        )) {
            val action = classifyMarkdownLink(raw)
            assertTrue("$raw must open", action is MarkdownLinkAction.Open)
            assertEquals(raw, (action as MarkdownLinkAction.Open).uri)
        }
    }

    @Test
    fun theSchemeComparisonIgnoresCaseAndSurroundingSpace() {
        val action = classifyMarkdownLink("  HTTPS://example.com  ")
        assertEquals("HTTPS://example.com", (action as MarkdownLinkAction.Open).uri)
    }

    @Test
    fun aFileUriIsCopiedAsAPathAndNeverOpened() {
        val action = classifyMarkdownLink("file:///C:/Users/me/report.pdf")
        assertTrue("a host file link is never opened: $action", action is MarkdownLinkAction.CopyPath)
        val copy = action as MarkdownLinkAction.CopyPath
        assertEquals("C:/Users/me/report.pdf", copy.path)
        assertEquals("report.pdf", copy.basename)
        assertTrue(LINK_COPIED_PREFIX.startsWith("已复制电脑端路径"))
    }

    @Test
    fun theAuthorityFormOfAFileUriAlsoGivesTheHostPath() {
        val copy = classifyMarkdownLink("file://C:/work/notes.md") as MarkdownLinkAction.CopyPath
        assertEquals("C:/work/notes.md", copy.path)
        assertEquals("notes.md", copy.basename)
        val posix = classifyMarkdownLink("file:///home/me/a.txt") as MarkdownLinkAction.CopyPath
        assertEquals("/home/me/a.txt", posix.path)
        assertEquals("a.txt", posix.basename)
    }

    @Test
    fun dangerousSchemesAreRefusedWithTheStandardNote() {
        for (raw in listOf(
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "content://com.example.provider/x",
            "data:text/html;base64,PHNjcmlwdD4="
        )) {
            val action = classifyMarkdownLink(raw)
            assertTrue("$raw must be refused", action is MarkdownLinkAction.Refuse)
            assertEquals(LINK_REFUSED_NOTE, (action as MarkdownLinkAction.Refuse).note)
        }
    }

    @Test
    fun unknownSchemesRelativePathsAndBlanksAreRefused() {
        for (raw in listOf("", "   ", "/etc/passwd", "#section", "example.com", "ftp://x/y")) {
            val action = classifyMarkdownLink(raw)
            assertTrue("$raw must be refused", action is MarkdownLinkAction.Refuse)
        }
        assertTrue(classifyMarkdownLink("file:") is MarkdownLinkAction.Refuse)
    }

    @Test
    fun theRefusalNoteIsThePlannedCopy() {
        assertEquals("不支持打开该类型链接", LINK_REFUSED_NOTE)
    }

    // -- the rendered annotation --------------------------------------------

    @Test
    fun everyLinkSpanCarriesAnAnnotationOverExactlyItsOwnCharacters() {
        val annotated = annotated(
            listOf(
                InlineSpan("前 "),
                InlineSpan("文档", link = "https://example.com"),
                InlineSpan(" 后")
            ),
            paletteFor("", false)
        ) { }
        val links = annotated.getLinkAnnotations(0, annotated.length)
        assertEquals(1, links.size)
        assertEquals("starts after the leading prose", 2, links[0].start)
        assertEquals("ends before the trailing prose", 4, links[0].end)
        assertTrue(links[0].item is LinkAnnotation.Clickable)
    }

    @Test
    fun aNonLinkSpanGetsNoAnnotation() {
        val annotated = annotated(listOf(InlineSpan("纯文本")), paletteFor("", false)) { }
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
    }

    @Test
    fun tappingAnAnnotationHandsTheRawTargetToTheOpener() {
        // The raw text reaches the classifier untouched, so file: and the
        // hostile schemes are decided at tap time, not at parse time.
        var tapped: String? = null
        val annotated = annotated(
            listOf(InlineSpan("报告", link = "file:///C:/work/report.pdf")),
            paletteFor("", false)
        ) { tapped = it }
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        (link.item as LinkAnnotation.Clickable).linkInteractionListener!!.onClick(link.item)
        assertEquals("file:///C:/work/report.pdf", tapped)
        assertTrue(classifyMarkdownLink(tapped!!) is MarkdownLinkAction.CopyPath)
    }

    @Test
    fun aBareUrlInTheBodyEndsUpAsOneAnnotation() {
        val paragraph = MarkdownParser.parse("见 https://example.com。")
            .filterIsInstance<MarkdownBlock.Paragraph>()
            .single()
        val annotated = annotated(paragraph.spans, paletteFor("", false)) { }
        val links = annotated.getLinkAnnotations(0, annotated.length)
        assertEquals(1, links.size)
        assertEquals(
            "https://example.com",
            annotated.text.substring(links[0].start, links[0].end)
        )
    }
}
