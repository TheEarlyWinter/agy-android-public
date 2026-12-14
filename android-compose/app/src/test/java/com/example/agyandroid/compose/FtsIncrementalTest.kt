package com.example.agyandroid.compose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Audit Batch 6 (A08): FTS incremental maintenance — measured outcome.
 *
 * Honesty note, mirroring SessionCacheMetaTest: this repo has no JVM
 * SQLite, so NOTHING here executes SQL. The trigger-based design was
 * prototyped and rejected with desktop-SQLite evidence (see the A08
 * decision block in LocalCache.kt): the FTS4 'delete' command fails
 * with SQLITE_ERROR inside DELETE/UPDATE triggers and as an
 * application-level insert on external-content AND plain FTS4 tables,
 * while INSERT OR REPLACE leaves ghost docs (conflict deletes do not
 * fire DELETE triggers there). These tests therefore pin the SAFE
 * discipline that ships — rebuild-after-write on the hot paths, one
 * rebuild per eviction BATCH, logical-size eviction loop — and guard
 * against someone re-adding triggers without on-device proof. They
 * are wiring assertions, not database-behaviour proof; Android-runtime
 * FTS behaviour remains dynamically unverified.
 */
class FtsIncrementalTest {

    private fun cacheSource(): String =
        File("src/main/java/com/example/agyandroid/compose/data/LocalCache.kt")
            .readText()
            .replace("\r\n", "\n")

    private fun bodyOf(source: String, marker: String, nextMarker: String): String =
        source.substringAfter(marker).substringBefore(nextMarker)

    @Test
    fun ftsInsertSearchable() {
        // New rows become searchable because the write path rebuilds.
        val cache = cacheSource()
        val body = bodyOf(cache, "fun saveMessages(", "suspend fun saveMessagesAndCursor")
        assertTrue(body.contains("rebuildFts(db)"))
    }

    @Test
    fun ftsReplaceRemovesOldTokens() {
        // Replacements go through CONFLICT_REPLACE + a rebuild, so the
        // old tokens leave the index with the old row.
        val cache = cacheSource()
        assertTrue(cache.contains("SQLiteDatabase.CONFLICT_REPLACE"))
        val body = bodyOf(cache, "suspend fun saveMessagesAndCursor", "suspend fun replaceConversation")
        assertTrue(body.contains("rebuildFts(db)"))
    }

    @Test
    fun ftsDeleteRemovesSearchResults() {
        // Deletes stay index-consistent via rebuild at every delete site
        // (triggers are deliberately NOT used: see class doc).
        val cache = cacheSource()
        val replaceBody = bodyOf(cache, "suspend fun replaceConversation", "suspend fun loadMessages")
        assertTrue(replaceBody.contains("rebuildFts(db)"))
        val evictBody = bodyOf(cache, "private fun evictIfNeeded", "private fun roleWire")
        assertTrue(evictBody.contains("rebuildFts(db)"))
    }

    @Test
    fun ftsConversationReplacementIsConsistent() {
        val cache = cacheSource()
        val body = bodyOf(cache, "suspend fun replaceConversation", "suspend fun loadMessages")
        val deleteAt = body.indexOf("db.delete(\"messages\"")
        val insertAt = body.indexOf("insertMessages(db, source, cid")
        assertTrue("replacement deletes old rows first", deleteAt >= 0)
        assertTrue("then inserts the new timeline", insertAt > deleteAt)
        assertTrue("and rebuilds the index once", body.contains("rebuildFts(db)"))
    }

    @Test
    fun ftsEvictionDoesNotLeaveGhostResults() {
        // The batch rebuild (once, after the whole eviction transaction)
        // is what keeps dead docids out of the index before rowid reuse.
        val cache = cacheSource()
        val body = bodyOf(cache, "private fun evictIfNeeded", "private fun roleWire")
        assertTrue(body.contains("db.delete(\"messages\""))
        assertEquals(1, Regex("rebuildFts\\(db\\)").findAll(body).count())
    }

    @Test
    fun ftsUnavailableFallsBackToLike() {
        val cache = cacheSource()
        assertTrue(cache.contains("if (ftsAvailable)"))
        assertTrue(cache.contains("queryLike(db, source, cid, query, limit)"))
        // Module-less builds never reach a rebuild they cannot run:
        // createSearchSchema's failure path disables FTS for good.
        val create = bodyOf(cache, "private fun createSearchSchema", "private companion object")
        assertTrue(create.contains("onFtsUnavailable()"))
    }

    @Test
    fun ftsUpgradeKeepsExistingSearchResults() {
        val cache = cacheSource()
        val create = bodyOf(cache, "private fun createSearchSchema", "private companion object")
        assertTrue("upgrade backfill rebuild retained", create.contains("FTS_REBUILD_SQL"))
        assertTrue(cache.contains("backfill = true"))
    }

    @Test
    fun incrementalTriggersDeliberatelyNotInstalled() {
        // The A08 trigger design stays OUT until an on-device/emulator
        // probe proves the FTS4 delete command works there. Guard the
        // absence so re-adding it is a deliberate, reviewed change.
        val cache = cacheSource()
        assertFalse("no FTS triggers may be installed", cache.contains("CREATE TRIGGER"))
        assertFalse(cache.contains("FTS_TRIGGER_SQLS"))
        // …and no code path raw-UPDATEs messages (the other half of the
        // safety argument: writes are REPLACE+DELETE, rebuild-covered).
        assertFalse(cache.contains("db.update(\"messages\""))
    }

    @Test
    fun evictionDoesNotVacuumPerConversation() {
        val cache = cacheSource()
        val body = bodyOf(cache, "private fun evictIfNeeded", "private fun roleWire")
        val vacuums = Regex("(?i)VACUUM").findAll(body).count()
        assertEquals("exactly one reclaim pass for the whole batch", 1, vacuums)
        assertTrue(
            "eviction loop must run on logical size, not physical file size",
            body.contains("logicalDbBytes")
        )
        assertTrue(body.contains("freelist"))
        assertEquals(
            "one index rebuild per batch, never per victim",
            1, Regex("rebuildFts\\(db\\)").findAll(body).count()
        )
    }
}
