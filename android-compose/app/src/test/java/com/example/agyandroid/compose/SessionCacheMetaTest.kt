package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.SESSION_ARCHIVED_ALTER_SQL
import com.example.agyandroid.compose.data.SESSION_CUSTOM_TITLE_ALTER_SQL
import com.example.agyandroid.compose.data.SESSION_PINNED_ALTER_SQL
import com.example.agyandroid.compose.data.SESSIONS_TABLE_FULL_SQL
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.cachedSessionSummary
import com.example.agyandroid.compose.data.sessionMetaAlterSqls
import com.example.agyandroid.compose.data.sessionMetaColumns
import com.example.agyandroid.compose.data.visibleSessions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.0 (F5b): the cached half of pin / alias / archive.
 *
 * The app has no JVM SQLite build, so the v3 -> v4 migration is proved at
 * the level it can be proved here — the exact ALTER statements, and when
 * each of them is emitted — exactly like [timelineVersionAlterSql] is. The
 * row decoding and the archived-with-pending rule are pure functions and
 * are tested for real.
 */
class SessionCacheMetaTest {

    /** The sessions table as v1.4.1 created it (no metadata columns). */
    private val v3Columns = setOf(
        "source", "cid", "title", "cwd", "updated_ms",
        "last_assistant_at", "pending", "accessed_ms"
    )

    private val v4Columns = v3Columns + setOf("pinned", "custom_title", "archived")

    @Test
    fun v3TableGetsAllThreeColumnsInOrder() {
        assertEquals(
            listOf(
                SESSION_PINNED_ALTER_SQL,
                SESSION_CUSTOM_TITLE_ALTER_SQL,
                SESSION_ARCHIVED_ALTER_SQL
            ),
            sessionMetaAlterSqls(v3Columns)
        )
    }

    @Test
    fun everyAlterKeepsExistingRowsReadable() {
        // A v1.4.1 row must survive the upgrade with the defaults the old
        // build implied: not pinned, no alias, not archived. That needs
        // NOT NULL plus a DEFAULT on every added column.
        for (sql in sessionMetaAlterSqls(v3Columns)) {
            assertTrue(sql, sql.startsWith("ALTER TABLE sessions ADD COLUMN "))
            assertTrue(sql, sql.contains(" NOT NULL DEFAULT "))
        }
        assertTrue(SESSION_PINNED_ALTER_SQL.endsWith("INTEGER NOT NULL DEFAULT 0"))
        assertTrue(SESSION_CUSTOM_TITLE_ALTER_SQL.endsWith("TEXT NOT NULL DEFAULT ''"))
        assertTrue(SESSION_ARCHIVED_ALTER_SQL.endsWith("INTEGER NOT NULL DEFAULT 0"))
    }

    @Test
    fun absentTableIsNeverAltered() {
        // The "no such table" failure: an absent sessions table means the
        // caller creates the full v4 shape instead of issuing an ALTER.
        assertTrue(sessionMetaAlterSqls(emptySet()).isEmpty())
    }

    @Test
    fun migrationIsIdempotent() {
        // Run once, then re-read the columns: nothing left to do.
        val afterFirstRun = sessionMetaAlterSqls(v3Columns)
        assertEquals(3, afterFirstRun.size)
        assertTrue(sessionMetaAlterSqls(v4Columns).isEmpty())
    }

    @Test
    fun partiallyMigratedTableOnlyAddsWhatIsMissing() {
        assertEquals(
            listOf(SESSION_ARCHIVED_ALTER_SQL),
            sessionMetaAlterSqls(v3Columns + setOf("pinned", "custom_title"))
        )
        assertEquals(
            listOf(SESSION_CUSTOM_TITLE_ALTER_SQL, SESSION_ARCHIVED_ALTER_SQL),
            sessionMetaAlterSqls(v3Columns + setOf("pinned"))
        )
    }

    @Test
    fun postMigrationCheckCoversExactlyTheThreeColumns() {
        // The migration reads the schema back after the ALTERs; that check
        // must name the same three columns the ALTERs add, no more, no less.
        assertEquals(setOf("pinned", "custom_title", "archived"), sessionMetaColumns())
        assertTrue(v4Columns.containsAll(sessionMetaColumns()))
        assertFalse(sessionMetaColumns().all { it in v3Columns })
    }

    @Test
    fun freshInstallSchemaCarriesTheColumns() {
        assertTrue(SESSIONS_TABLE_FULL_SQL.startsWith("CREATE TABLE IF NOT EXISTS sessions ("))
        assertTrue(SESSIONS_TABLE_FULL_SQL.contains("pinned INTEGER NOT NULL DEFAULT 0"))
        assertTrue(SESSIONS_TABLE_FULL_SQL.contains("custom_title TEXT NOT NULL DEFAULT ''"))
        assertTrue(SESSIONS_TABLE_FULL_SQL.contains("archived INTEGER NOT NULL DEFAULT 0"))
        // The primary key and the LRU column the rest of the cache relies on
        // are still there.
        assertTrue(SESSIONS_TABLE_FULL_SQL.contains("PRIMARY KEY(source, cid)"))
        assertTrue(SESSIONS_TABLE_FULL_SQL.contains("accessed_ms INTEGER"))
    }

    @Test
    fun cachedRowWithoutMetaReadsAsPlain() {
        // 0 / NULL is what every row cached by v1.4.1 reads back as.
        val row = cachedSessionSummary(
            source = Source.Desktop,
            cid = "abc",
            title = "宿主标题",
            cwd = "/work",
            updatedMs = 100,
            lastAssistantAt = 42,
            pending = true,
            pinnedFlag = 0,
            customTitleValue = null,
            archivedFlag = 0
        )
        val expected = SessionSummary(
            cid = "abc", source = "desktop", title = "宿主标题", cwd = "/work",
            updatedMs = 100, lastAssistantAt = 42, pending = true
        )
        assertEquals(expected, row)
        assertFalse(row.pinned)
        assertFalse(row.archived)
        assertEquals("", row.customTitle)
    }

    @Test
    fun cachedRowCarriesPinAliasAndArchive() {
        val row = cachedSessionSummary(
            source = Source.Desktop,
            cid = "abc",
            title = "宿主标题",
            cwd = "/work",
            updatedMs = 1,
            lastAssistantAt = 0,
            pending = false,
            pinnedFlag = 1,
            customTitleValue = "  改名后  ",
            archivedFlag = 1
        )
        assertTrue(row.pinned)
        assertTrue(row.archived)
        // The cache stores the alias as the bridge validated it; the display
        // helper is what trims, so the raw value comes back untouched here.
        assertEquals("  改名后  ", row.customTitle)
        // The host title stays the host title — the alias never overwrites it.
        assertEquals("宿主标题", row.title)
    }

    @Test
    fun archivedRowsLeaveTheDefaultListButKeepPendingOnes() {
        // The home inbox and 「最近活跃」 both call this with false; a pending
        // approval / question must never be swallowed by the archive flag.
        val rows = listOf(
            SessionSummary(cid = "a", updatedMs = 3),
            SessionSummary(cid = "b", updatedMs = 2, archived = true),
            SessionSummary(cid = "c", updatedMs = 1, archived = true, pending = true)
        )
        assertEquals(listOf("a", "c"), visibleSessions(rows, showArchived = false).map { it.cid })
        assertEquals(listOf("b", "c"), visibleSessions(rows, showArchived = true).map { it.cid })
    }
}
