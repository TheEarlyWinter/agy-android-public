package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.SessionMetaPatch
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.archiveUnbindsHome
import com.example.agyandroid.compose.data.archivedCount
import com.example.agyandroid.compose.data.effectiveShowArchived
import com.example.agyandroid.compose.data.filterSessionsWithMeta
import com.example.agyandroid.compose.data.sessionDisplayTitle
import com.example.agyandroid.compose.data.sortSessionsWithMeta
import com.example.agyandroid.compose.data.trimSessionAlias
import com.example.agyandroid.compose.data.visibleSessions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.0 (F5): the pure half of session pin / alias / archive — ordering,
 * dual-hit search, the archived segment, the home-unbind rule, and the wire
 * shape of the three-state PATCH body.
 */
class SessionMetaUiTest {

    private fun row(
        cid: String,
        title: String = "",
        updatedMs: Long = 0,
        pending: Boolean = false,
        pinned: Boolean = false,
        customTitle: String = "",
        archived: Boolean = false,
        cwd: String = ""
    ) = SessionSummary(
        cid = cid, source = "desktop", title = title, cwd = cwd, updatedMs = updatedMs,
        pending = pending, pinned = pinned, customTitle = customTitle, archived = archived
    )

    @Test
    fun pinnedRowsComeFirstThenPendingThenNewest() {
        val rows = listOf(
            row("a", updatedMs = 100),
            row("b", updatedMs = 900),
            row("c", updatedMs = 500, pending = true),
            row("d", updatedMs = 1, pinned = true),
            row("e", updatedMs = 50, pinned = true)
        )
        val sorted = sortSessionsWithMeta(rows).map { it.cid }
        // The pinned block leads; inside it (and inside the rest) the usual
        // pending-then-newest order applies, so both blocks feel familiar.
        assertEquals(listOf("e", "d", "c", "b", "a"), sorted)
    }

    @Test
    fun sortingIsStableForEqualRows() {
        val rows = listOf(row("a", updatedMs = 5), row("b", updatedMs = 5), row("c", updatedMs = 5))
        assertEquals(listOf("a", "b", "c"), sortSessionsWithMeta(rows).map { it.cid })
    }

    @Test
    fun searchHitsAliasAndOriginalTitle() {
        val rows = listOf(
            row("a", title = "验收主对话", customTitle = "装修"),
            row("b", title = "写测试", customTitle = "")
        )
        // By the alias.
        assertEquals(listOf("a"), filterSessionsWithMeta(rows, "装修").map { it.cid })
        // By the host title the user renamed away from.
        assertEquals(listOf("a"), filterSessionsWithMeta(rows, "验收").map { it.cid })
        // By cwd, as before.
        val withCwd = listOf(row("c", title = "x", cwd = "C:/work/proj"))
        assertEquals(listOf("c"), filterSessionsWithMeta(withCwd, "proj").map { it.cid })
        // Blank query keeps everything.
        assertEquals(2, filterSessionsWithMeta(rows, "  ").size)
    }

    @Test
    fun displayTitlePrefersAliasThenTitle() {
        assertEquals("装修", sessionDisplayTitle(row("a", title = "验收主对话", customTitle = " 装修 ")))
        assertEquals("验收主对话", sessionDisplayTitle(row("a", title = "验收主对话")))
        // No title at all: cwd tail, else short id (the old fallback chain).
        assertEquals("proj", sessionDisplayTitle(row("a", cwd = "C:/work/proj")))
        assertEquals("abcdefgh", sessionDisplayTitle(row("abcdefgh-1111")))
    }

    @Test
    fun archivedRowsHideFromActiveSegmentButCount() {
        val rows = listOf(
            row("a", archived = false),
            row("b", archived = true),
            row("c", archived = true)
        )
        assertEquals(2, archivedCount(rows))
        assertEquals(listOf("a"), visibleSessions(rows, showArchived = false).map { it.cid })
        assertEquals(listOf("b", "c"), visibleSessions(rows, showArchived = true).map { it.cid })
    }

    @Test
    fun archivedRowWithPendingWorkIsNeverSwallowed() {
        val rows = listOf(row("a", archived = true, pending = true), row("b", archived = true))
        // The active segment keeps the one that needs the user.
        assertEquals(listOf("a"), visibleSessions(rows, showArchived = false).map { it.cid })
    }

    @Test
    fun restoringAnArchivedRowPutsItBackInTheActiveList() {
        val archived = row("a", archived = true)
        // Restore = the same row with the flag flipped (what setSessionMeta does
        // optimistically and what the bridge's answer confirms).
        val restored = archived.copy(archived = false)
        assertEquals(0, archivedCount(listOf(restored)))
        assertEquals(listOf("a"), visibleSessions(listOf(restored), showArchived = false).map { it.cid })
    }

    @Test
    fun archivingTheHomeConversationUnbindsOnlyThatRow() {
        assertTrue(archiveUnbindsHome(archived = true, homeCid = "a", cid = "a"))
        assertFalse(archiveUnbindsHome(archived = false, homeCid = "a", cid = "a"))
        assertFalse(archiveUnbindsHome(archived = true, homeCid = "b", cid = "a"))
        // No standing home conversation: nothing to unbind.
        assertFalse(archiveUnbindsHome(archived = true, homeCid = "", cid = "a"))
    }

    @Test
    fun aliasIsTrimmedFlattenedAndCappedAt80() {
        assertEquals("装修", trimSessionAlias("  装修  "))
        assertEquals("", trimSessionAlias("   "))
        assertEquals("a b c", trimSessionAlias("a\nb\r\nc"))
        val long = "汉".repeat(200)
        assertEquals(80, trimSessionAlias(long).length)
        assertEquals("汉".repeat(80), trimSessionAlias(long))
    }

    @Test
    fun patchOmitsUnsetFieldsOnTheWire() {
        // explicitNulls = false: a null field is "leave it alone" and must not
        // travel at all, or the bridge would read it as an explicit clear.
        assertEquals("{}", BridgeJson.encodeToString(SessionMetaPatch.serializer(), SessionMetaPatch()))
        assertEquals(
            "{\"archived\":false}",
            BridgeJson.encodeToString(SessionMetaPatch.serializer(), SessionMetaPatch(archived = false))
        )
        // An empty string IS a value: it means "restore the host title".
        assertTrue(
            BridgeJson.encodeToString(SessionMetaPatch.serializer(), SessionMetaPatch(customTitle = ""))
                .contains("\"customTitle\":\"\"")
        )
    }

    @Test
    fun oldBridgeRowsDecodeWithDefaults() {
        val json = """{"cid":"a","source":"desktop","title":"旧会话","updatedMs":5,"pending":false}"""
        val decoded = BridgeJson.decodeFromString(SessionSummary.serializer(), json)
        assertFalse(decoded.pinned)
        assertFalse(decoded.archived)
        assertEquals("", decoded.customTitle)
    }

    @Test
    fun restoringLastArchivedRowSnapsBackToActiveSegment() {
        assertTrue(effectiveShowArchived(showArchived = true, archivedTotal = 1))
        assertFalse(effectiveShowArchived(showArchived = true, archivedTotal = 0))
        assertFalse(effectiveShowArchived(showArchived = false, archivedTotal = 2))
    }
}
