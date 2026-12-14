package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.buildSearchSnippet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The excerpt builder behind local search: plain substring semantics,
 * case-insensitive, with an ellipsis on any cut side, surrogate-safe cut
 * points, and a highlight range that indexes the returned snippet (not the
 * original text).
 */
class SearchSnippetTest {

    private val ellipsis = "\u2026"

    /** A snippet must never expose half of a surrogate pair. */
    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
                i += 2
            } else if (Character.isLowSurrogate(c)) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    private fun highlighted(text: String, query: String, radius: Int = 36): String {
        val slice = buildSearchSnippet(text, query, radius)
        assertNotNull("expected a hit for '$query'", slice)
        return slice!!.snippet.substring(slice.matchStart, slice.matchEnd)
    }

    @Test
    fun chineseHitIsExcerptedAroundTheMatch() {
        val text = "甲".repeat(40) + "本地检索" + "乙".repeat(40)
        val slice = buildSearchSnippet(text, "本地检索")!!
        assertEquals(2 * 36 + 4 + 2, slice.snippet.length)
        assertTrue(slice.snippet.startsWith(ellipsis))
        assertTrue(slice.snippet.endsWith(ellipsis))
        assertEquals("本地检索", slice.snippet.substring(slice.matchStart, slice.matchEnd))
        // 36 leading + 36 trailing characters of context survive the cut.
        assertTrue(slice.snippet.substring(1, slice.matchStart).all { it == '甲' })
        assertTrue(slice.snippet.substring(slice.matchEnd, slice.snippet.length - 1).all { it == '乙' })
    }

    @Test
    fun englishMatchIgnoresCaseButKeepsOriginalSpelling() {
        val text = "The Quick Brown Fox jumps over the lazy dog"
        val slice = buildSearchSnippet(text, "QUICK")!!
        assertEquals(text, slice.snippet)
        assertEquals(4, slice.matchStart)
        assertEquals(9, slice.matchEnd)
        assertEquals("Quick", slice.snippet.substring(slice.matchStart, slice.matchEnd))
    }

    @Test
    fun matchCaseInsensitivelyAcrossMixedCaseQuery() {
        val text = "the Artifact Sidebar mirrors the working directory"
        assertEquals("Artifact Sidebar", highlighted(text, "artifact sidebar"))
        assertEquals("the Artifact Sidebar", highlighted(text, "THE ARTIFACT SIDEBAR"))
    }

    @Test
    fun matchAtTheStartHasNoLeadingEllipsis() {
        val text = "needle in the middle of a short line"
        val slice = buildSearchSnippet(text, "needle")!!
        assertEquals(text, slice.snippet)
        assertEquals(0, slice.matchStart)
        assertEquals(6, slice.matchEnd)
        assertFalse(slice.snippet.startsWith(ellipsis))
    }

    @Test
    fun matchAtTheEndHasNoTrailingEllipsis() {
        val text = "a".repeat(50) + "TARGET"
        val slice = buildSearchSnippet(text, "TARGET")!!
        assertTrue(slice.snippet.startsWith(ellipsis))
        assertFalse(slice.snippet.endsWith(ellipsis))
        assertEquals("TARGET", slice.snippet.takeLast(6))
        assertEquals(37, slice.matchStart)
        assertEquals(43, slice.matchEnd)
        assertEquals("TARGET", slice.snippet.substring(slice.matchStart, slice.matchEnd))
    }

    @Test
    fun matchInTheMiddleKeepsRadiusOnBothSides() {
        val text = "0123456789HELLOabcdefghij"
        val slice = buildSearchSnippet(text, "HELLO", radius = 5)!!
        assertEquals(ellipsis + "56789HELLOabcde" + ellipsis, slice.snippet)
        assertEquals(6, slice.matchStart)
        assertEquals(11, slice.matchEnd)
        assertEquals("HELLO", slice.snippet.substring(slice.matchStart, slice.matchEnd))
    }

    @Test
    fun shortTextIsNotTruncatedAndHighlightStillLands() {
        val text = "短文本里检索"
        val slice = buildSearchSnippet(text, "检索")!!
        assertEquals(text, slice.snippet)
        assertEquals(4, slice.matchStart)
        assertEquals(6, slice.matchEnd)
    }

    @Test
    fun emptyQueryOrEmptyTextYieldsNothing() {
        assertNull(buildSearchSnippet("some cached message", ""))
        assertNull(buildSearchSnippet("", "message"))
        assertNull(buildSearchSnippet("", ""))
    }

    @Test
    fun noHitYieldsNothing() {
        assertNull(buildSearchSnippet("cached messages only", "zzz"))
        // Case folding must not turn a miss into a hit.
        assertNull(buildSearchSnippet("本地缓存检索", "远程下载"))
    }

    @Test
    fun likeAndFtsMetacharactersArePlainText() {
        val text = "磁盘占用 100% 时触发清理，标识 a_b 与 \"quoted\" 以及 *star*"
        assertEquals("100%", highlighted(text, "100%"))
        assertEquals("a_b", highlighted(text, "a_b"))
        assertEquals("\"quoted\"", highlighted(text, "\"quoted\""))
        assertEquals("*star*", highlighted(text, "*star*"))
        // Nothing crashes on operator-only queries; a miss stays a miss.
        assertNull(buildSearchSnippet(text, "%%%"))
        assertNull(buildSearchSnippet(text, "\"*("))
    }

    @Test
    fun veryLongBodyNeverThrowsOrExceedsTheWindow() {
        val text = "x".repeat(200_000) + "NEEDLE" + "y".repeat(200_000)
        val slice = buildSearchSnippet(text, "NEEDLE")
        assertNotNull(slice)
        assertEquals(2 * 36 + 6 + 2, slice!!.snippet.length)
        assertEquals("NEEDLE", slice.snippet.substring(slice.matchStart, slice.matchEnd))
        // A cut window is bounded even at both ends of the body.
        assertTrue(slice.snippet.substring(1, slice.matchStart).all { it == 'x' })
        assertTrue(slice.snippet.substring(slice.matchEnd, slice.snippet.length - 1).all { it == 'y' })
    }

    @Test
    fun zeroRadiusKeepsOnlyTheMatch() {
        val text = "0123456789HELLOabcdefghij"
        val slice = buildSearchSnippet(text, "HELLO", radius = 0)!!
        assertEquals(ellipsis + "HELLO" + ellipsis, slice.snippet)
        assertEquals(1, slice.matchStart)
        assertEquals(6, slice.matchEnd)
    }

    @Test
    fun cutPointsNeverSplitASurrogatePair() {
        val emoji = "\uD83D\uDE00" // one code point, two chars
        // Leading cut would land on the low surrogate: back off one char.
        val leading = "ab" + emoji + "TARGETxyz"
        val leadSlice = buildSearchSnippet(leading, "TARGET", radius = 1)!!
        assertFalse("lone surrogate in ${leadSlice.snippet}", hasLoneSurrogate(leadSlice.snippet))
        assertEquals(ellipsis + emoji + "TARGETx" + ellipsis, leadSlice.snippet)
        assertEquals(3, leadSlice.matchStart)
        assertEquals(9, leadSlice.matchEnd)
        assertEquals("TARGET", leadSlice.snippet.substring(leadSlice.matchStart, leadSlice.matchEnd))

        // Trailing cut would land on the low surrogate: back off one char.
        val trailing = "TARGET" + emoji + "xy"
        val trailSlice = buildSearchSnippet(trailing, "TARGET", radius = 1)!!
        assertFalse("lone surrogate in ${trailSlice.snippet}", hasLoneSurrogate(trailSlice.snippet))
        assertEquals("TARGET" + ellipsis, trailSlice.snippet)
        assertEquals(0, trailSlice.matchStart)
        assertEquals(6, trailSlice.matchEnd)
    }
}
