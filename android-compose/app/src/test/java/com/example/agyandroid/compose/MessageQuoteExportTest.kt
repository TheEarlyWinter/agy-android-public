package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.QuoteExport
import com.example.agyandroid.compose.data.Role
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

// v1.5.0 F7: the quote/export rules are pure functions, so every promise
// in the plan (120/800 code-point caps, surrogate safety, no bare quote,
// sanitised file name, BOM-free UTF-8) is pinned here on the JVM.
class MessageQuoteExportTest {

    private fun cps(s: String): Int = s.codePointCount(0, s.length)

    @Test
    fun blankMessageIsNotQuotable() {
        assertNull(QuoteExport.quotedFrom("AGY", ""))
        assertNull(QuoteExport.quotedFrom("AGY", "   \n  "))
    }

    @Test
    fun previewIsCappedAt120CodePoints() {
        val quote = QuoteExport.quotedFrom("我", "a".repeat(200))!!
        assertEquals(QuoteExport.PREVIEW_LIMIT + 1, cps(quote.preview))
        assertTrue(quote.preview.endsWith("…"))
        assertTrue(quote.preview.startsWith("a".repeat(QuoteExport.PREVIEW_LIMIT)))
    }

    @Test
    fun fullTextIsCappedAt800CodePoints() {
        val quote = QuoteExport.quotedFrom("我", "字".repeat(1200))!!
        assertEquals(QuoteExport.FULL_LIMIT + 1, cps(quote.fullText))
        assertEquals("字".repeat(QuoteExport.FULL_LIMIT) + "…", quote.fullText)
    }

    @Test
    fun shortTextIsUntouched() {
        val quote = QuoteExport.quotedFrom("我", "你好")!!
        assertEquals("你好", quote.preview)
        assertEquals("你好", quote.fullText)
    }

    @Test
    fun truncationNeverSplitsSurrogatePair() {
        val grin = "\uD83D\uDE00"
        val text = grin.repeat(3)
        val cut = QuoteExport.truncate(text, 2)
        assertEquals(3, cps(cut))
        assertTrue(cut.startsWith(grin + grin))
        assertTrue(cut.endsWith("…"))
        // no lone surrogate survives: round-tripping through UTF-16 must
        // keep every high surrogate paired with a low one.
        var i = 0
        while (i < cut.length) {
            val ch = cut[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("lone high surrogate at $i", i + 1 < cut.length)
                assertTrue(Character.isLowSurrogate(cut[i + 1]))
                i += 2
            } else {
                assertTrue("lone low surrogate at $i", !Character.isLowSurrogate(ch))
                i += 1
            }
        }
        assertEquals(grin + "…", QuoteExport.truncate(grin + "x", 1))
    }

    @Test
    fun quoteBlockPrefixesEveryLine() {
        val quote = QuoteExport.quotedFrom("AGY", "第一行\n第二行\n\n第四行")!!
        assertEquals(
            "> 引用（AGY）：\n> 第一行\n> 第二行\n> \n> 第四行",
            QuoteExport.quoteBlock(quote)
        )
    }

    @Test
    fun quoteBlockNormalisesCrlf() {
        val quote = QuoteExport.quotedFrom("我", "a\r\nb\rc")!!
        assertEquals("> 引用（我）：\n> a\n> b\n> c", QuoteExport.quoteBlock(quote))
    }

    @Test
    fun quoteHeaderCannotBeBrokenByANewlineInTheRole() {
        val quote = QuoteExport.quotedFrom("哈\n基米", "正文")!!
        assertEquals("哈 基米", quote.roleLabel)
    }

    @Test
    fun composedMessagePutsQuoteFirstThenABlankLine() {
        val quote = QuoteExport.quotedFrom("AGY", "原文")!!
        assertEquals("> 引用（AGY）：\n> 原文\n\n我的追问", QuoteExport.composedMessage(quote, "  我的追问 "))
    }

    @Test
    fun blankInputNeverSendsABareQuote() {
        val quote = QuoteExport.quotedFrom("AGY", "原文")!!
        assertEquals("", QuoteExport.composedMessage(quote, ""))
        assertEquals("", QuoteExport.composedMessage(quote, "   "))
    }

    @Test
    fun noQuoteLeavesTheTypedTextAlone() {
        assertEquals("你好", QuoteExport.composedMessage(null, " 你好 "))
    }

    @Test
    fun safeFilePrefixStripsSeparatorsAndControls() {
        val name = QuoteExport.safeFilePrefix("a/b:c*d?e\"f<g>h|i\nj..")
        assertEquals("a-b-c-d-e-f-g-h-i-j", name)
    }

    @Test
    fun safeFilePrefixFallsBackWhenNothingIsLeft() {
        assertEquals(QuoteExport.FALLBACK_PREFIX, QuoteExport.safeFilePrefix(""))
        assertEquals(QuoteExport.FALLBACK_PREFIX, QuoteExport.safeFilePrefix("///..\\"))
        assertEquals(QuoteExport.FALLBACK_PREFIX, QuoteExport.safeFilePrefix("   "))
    }

    @Test
    fun safeFilePrefixIsBoundedWithoutSplittingAPair() {
        val name = QuoteExport.safeFilePrefix("\uD83D\uDE00".repeat(60))
        assertEquals(QuoteExport.PREFIX_LIMIT, cps(name))
        // Each unit is one code point, so the stem holds exactly 30 pairs.
        assertEquals(QuoteExport.PREFIX_LIMIT * 2, name.length)
    }

    @Test
    fun exportFileNameIsPrefixStampAndExtension() {
        val zone = ZoneId.of("Asia/Shanghai")
        val ms = ZonedDateTime.of(2026, 12, 12, 0, 5, 30, 0, zone)
            .toInstant().toEpochMilli()
        assertEquals("AGY-20261212-000530.md", QuoteExport.exportFileName("AGY", ms, zone))
        assertEquals("message-20261212-000530.md", QuoteExport.exportFileName(" ", ms, zone))
    }

    @Test
    fun markdownBytesAreUtf8WithoutBomAndEndWithOneNewline() {
        val bytes = QuoteExport.markdownBytes("\uFEFFa\r\nb\r\n\r\n")
        assertTrue(bytes.isNotEmpty())
        val head = bytes.take(3).map { it.toInt() and 0xFF }
        assertTrue("BOM must not lead the file", head != listOf(0xEF, 0xBB, 0xBF))
        assertArrayEquals("a\nb\n".toByteArray(Charsets.UTF_8), bytes)
    }

    @Test
    fun emptyExportStaysAnEmptyFile() {
        assertArrayEquals(ByteArray(0), QuoteExport.markdownBytes("\n\n"))
        assertEquals("", QuoteExport.normalizeMarkdown("\uFEFF"))
    }

    @Test
    fun pruneKeepsTheNewestExports() {
        val existing = (1..25).map { "m-$it.md" to it.toLong() }
        val doomed = QuoteExport.exportsToPrune(existing)
        assertEquals(5, doomed.size)
        assertEquals(listOf("m-1.md", "m-2.md", "m-3.md", "m-4.md", "m-5.md"), doomed)
        assertEquals(emptyList<String>(), QuoteExport.exportsToPrune(existing.take(20)))
        assertEquals(emptyList<String>(), QuoteExport.exportsToPrune(existing, keep = -1))
    }

    @Test
    fun aSentQuoteRoundTripsBackIntoALeadingBlock() {
        val quote = QuoteExport.quotedFrom("AGY", "第一行\n第二行")!!
        val sent = QuoteExport.composedMessage(quote, "我的追问")
        val parsed = QuoteExport.leadingQuote(sent)!!
        assertEquals("AGY", parsed.roleLabel)
        assertEquals("第一行\n第二行", parsed.body)
        assertEquals("我的追问", parsed.remainder)
    }

    @Test
    fun plainTextIsNotMistakenForAQuote() {
        assertNull(QuoteExport.leadingQuote("我的追问"))
        assertNull(QuoteExport.leadingQuote("> 随手写的引用"))
        assertNull(QuoteExport.leadingQuote("> 引用（AGY）："))
        assertNull(QuoteExport.leadingQuote("> 引用（AGY）：\n我的追问"))
    }

    @Test
    fun roleLabelsFollowTheChatContract() {
        assertEquals("我", QuoteExport.roleLabel(Role.User, "AGY"))
        assertEquals("AGY", QuoteExport.roleLabel(Role.Assistant, "AGY"))
        assertEquals(QuoteExport.FALLBACK_ROLE, QuoteExport.roleLabel(Role.Assistant, "  "))
        assertEquals(QuoteExport.FALLBACK_ROLE, QuoteExport.roleLabel(Role.Tool, "AGY"))
        assertEquals(QuoteExport.FALLBACK_ROLE, QuoteExport.roleLabel(Role.System, "AGY"))
    }
}
