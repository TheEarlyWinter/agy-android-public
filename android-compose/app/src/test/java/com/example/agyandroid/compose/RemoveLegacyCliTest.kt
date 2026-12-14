package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.LEGACY_CLI_KEY_PREFIX
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.StoredPendingSend
import com.example.agyandroid.compose.data.StoredQueuedSend
import com.example.agyandroid.compose.data.convKey
import com.example.agyandroid.compose.data.isLegacyCliSource
import com.example.agyandroid.compose.data.legacyCliCursorKeys
import com.example.agyandroid.compose.data.syncCursorKey
import com.example.agyandroid.compose.data.withoutLegacyCliKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The retired CLI data source: its wire name is gone, and everything it left
 * on a device is dropped exactly once. `desktop` data must survive untouched
 * — that is the hard assertion of this file.
 */
class RemoveLegacyCliTest {

    private fun sourceOf(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath")
            .readText()
            .normalizeNewlines()

    // -- 1. the wire name is gone -------------------------------------------

    @Test
    fun desktopIsTheOnlySourceLeft() {
        assertEquals("one source only", 1, Source.entries.size)
        assertEquals(Source.Desktop, Source.entries.single())
        assertEquals("desktop", Source.Desktop.wire)
    }

    @Test
    fun fromWireRejectsTheRetiredName() {
        assertEquals(Source.Desktop, Source.fromWire("desktop"))
        assertNull("cli must not resolve any more", Source.fromWire("cli"))
        assertNull(Source.fromWire(""))
        assertNull(Source.fromWire("CLI"))
        assertNull(Source.fromWire("desktop "))
        assertTrue(Source.isValid("desktop"))
        assertFalse(Source.isValid("cli"))
    }

    @Test
    fun theEnumStillSerializesToTheDesktopWireName() {
        assertEquals("\"desktop\"", BridgeJson.encodeToString(Source.serializer(), Source.Desktop))
        assertEquals(
            Source.Desktop,
            BridgeJson.decodeFromString(Source.serializer(), "\"desktop\"")
        )
    }

    @Test
    fun noProductionCodeNamesTheRetiredSourceAnyMore() {
        // The only surviving mentions are the migration itself and this
        // constant; every UI/controller/store path must be source-free.
        val offenders = listOf(
            "data/AppController.kt",
            "data/Store.kt",
            "data/Protocol.kt",
            "ui/HomeScreen.kt",
            "ui/HomeTodayPane.kt",
            "ui/SessionsScreen.kt",
            "ui/SettingsScreen.kt",
            "ui/ChatScreen.kt",
            "ui/RunningTasksSheet.kt"
        ).filter { rel -> sourceOf(rel).contains("Source.Cli") }
        assertTrue("still branching on the retired source: $offenders", offenders.isEmpty())
    }

    // -- 2. prefs one-shot purge --------------------------------------------

    private fun cliKeyed(): AppPrefs = AppPrefs(
        lastSource = "cli",
        lastCid = "cli-conv",
        homeSessionSource = "cli",
        homeSessionCid = "cli-home",
        lastReadAt = mapOf(
            convKey("cli", "c1") to 5L,
            convKey("desktop", "c1") to 7L
        ),
        drafts = mapOf(
            convKey("cli", "c1") to "cli 草稿",
            convKey("desktop", "c1") to "桌面草稿"
        ),
        pendingSends = mapOf(
            convKey("cli", "c1") to listOf(StoredPendingSend(clientMessageId = "m1", text = "cli")),
            convKey("desktop", "c1") to listOf(StoredPendingSend(clientMessageId = "m2", text = "桌面"))
        ),
        recoveredSends = mapOf(
            convKey("cli", "c1") to listOf(StoredPendingSend(clientMessageId = "m3")),
            convKey("desktop", "c1") to listOf(StoredPendingSend(clientMessageId = "m4"))
        ),
        queuedSends = mapOf(
            convKey("cli", "c1") to listOf(StoredQueuedSend(queueId = "q1")),
            convKey("desktop", "c1") to listOf(StoredQueuedSend(queueId = "q2"))
        )
    )

    @Test
    fun purgingDropsEveryCliTraceAndKeepsDesktopByteForByte() {
        val (purged, changed) = cliKeyed().purgedLegacyCli()

        assertTrue("the flag flips so the purge never runs twice", changed)
        assertTrue(purged.cliDataPurged)

        assertEquals("desktop", purged.lastSource)
        assertEquals("", purged.lastCid)
        assertEquals("desktop", purged.homeSessionSource)
        assertEquals("", purged.homeSessionCid)

        // Hard assertion: the desktop half is exactly what it was.
        assertEquals(mapOf(convKey("desktop", "c1") to 7L), purged.lastReadAt)
        assertEquals(mapOf(convKey("desktop", "c1") to "桌面草稿"), purged.drafts)
        assertEquals(
            mapOf(convKey("desktop", "c1") to listOf(StoredPendingSend(clientMessageId = "m2", text = "桌面"))),
            purged.pendingSends
        )
        assertEquals(
            mapOf(convKey("desktop", "c1") to listOf(StoredPendingSend(clientMessageId = "m4"))),
            purged.recoveredSends
        )
        assertEquals(
            mapOf(convKey("desktop", "c1") to listOf(StoredQueuedSend(queueId = "q2"))),
            purged.queuedSends
        )
        // And nothing `cli|`-keyed survived.
        listOf(purged.lastReadAt, purged.drafts, purged.pendingSends, purged.recoveredSends, purged.queuedSends)
            .forEach { map -> assertTrue(map.keys.none { it.startsWith(LEGACY_CLI_KEY_PREFIX) }) }
    }

    @Test
    fun aSecondRunIsANoOpAndReturnsTheSameInstance() {
        val (once, changed) = cliKeyed().purgedLegacyCli()
        assertTrue(changed)
        val (twice, changedAgain) = once.purgedLegacyCli()
        assertFalse("an already-purged prefs must not report work", changedAgain)
        assertSame("no change means no rebuild, no re-save", once, twice)
    }

    @Test
    fun desktopConversationsThatMerelyMentionCliSurvive() {
        // A cid can contain the letters "cli"; only the source segment counts.
        val prefs = AppPrefs(
            lastSource = "desktop",
            lastCid = "cli-like-cid",
            homeSessionSource = "desktop",
            homeSessionCid = "cli-home",
            drafts = mapOf(
                convKey("desktop", "cli-like-cid") to "keep me",
                convKey("desktop", "cli") to "keep me too",
                "clix|abc" to "not the separator either"
            )
        )
        val (purged, _) = prefs.purgedLegacyCli()
        assertEquals("desktop", purged.lastSource)
        assertEquals("cli-like-cid", purged.lastCid)
        assertEquals("cli-home", purged.homeSessionCid)
        assertEquals(
            setOf(
                convKey("desktop", "cli-like-cid"),
                convKey("desktop", "cli"),
                "clix|abc"
            ),
            purged.drafts.keys
        )
    }

    @Test
    fun anUntouchedMapKeepsItsInstance() {
        val desktopOnly = mapOf(convKey("desktop", "c1") to 1L)
        assertSame(desktopOnly, desktopOnly.withoutLegacyCliKeys())
        val mixed = desktopOnly + (convKey("cli", "c1") to 2L)
        assertEquals(desktopOnly, mixed.withoutLegacyCliKeys())
    }

    @Test
    fun onlyTheExactCliSourceCounts() {
        assertTrue(isLegacyCliSource("cli"))
        assertFalse(isLegacyCliSource("desktop"))
        assertFalse(isLegacyCliSource(""))
        assertFalse(isLegacyCliSource("CLI"))
        assertFalse(isLegacyCliSource("cli2"))
    }

    @Test
    fun thePurgeFlagRoundTripsThroughThePrefsJson() {
        val (purged, _) = cliKeyed().purgedLegacyCli()
        val decoded = BridgeJson.decodeFromString<AppPrefs>(BridgeJson.encodeToString(purged))
        assertTrue("the one-shot marker must persist", decoded.cliDataPurged)
        assertEquals(purged, decoded)
        // A blob written before the flag existed decodes to false, so the
        // migration still runs for it.
        val legacy = BridgeJson.decodeFromString<AppPrefs>("""{"lastSource":"cli"}""")
        assertFalse(legacy.cliDataPurged)
    }

    // -- 3. the cached coverage cursors -------------------------------------

    @Test
    fun onlyCliCoverageCursorsAreSelected() {
        val keys = listOf(
            syncCursorKey("cli", "c1"),
            syncCursorKey("desktop", "c1"),
            syncCursorKey("cli", "c2"),
            syncCursorKey("desktop", "cli-looking-cid"),
            "device_owner"
        )
        assertEquals(
            listOf(syncCursorKey("cli", "c1"), syncCursorKey("cli", "c2")),
            legacyCliCursorKeys(keys.asSequence())
        )
    }

    @Test
    fun aLikePatternWouldHaveMatchedTheDesktopRowToo() {
        // Why the purge selects keys in Kotlin instead of using LIKE: the
        // separator is a NUL, and SQLite truncates both sides of a LIKE at
        // the first NUL. `sqlite3` 3.50.6, on these two rows:
        //   key LIKE 'sync_cursor'||char(0)||'cli'||char(0)||'%'  -> 2 rows
        // i.e. the desktop cursor would have been deleted as well. The
        // byte-exact selector picks exactly one.
        val desktop = syncCursorKey("desktop", "c1")
        val cli = syncCursorKey("cli", "c1")
        assertEquals('\u0000', cli[11])
        assertEquals(listOf(cli), legacyCliCursorKeys(sequenceOf(desktop, cli)))
    }

    @Test
    fun thePurgeNeitherDropsNorRebuildsAcrossSources() {
        // Shape gate on the real SQL: every DELETE must be scoped to the
        // retired source, and the FTS rebuild must be conditional on rows
        // actually having been deleted.
        val text = sourceOf("data/LocalCache.kt")
        val body = text.substringAfter("suspend fun purgeLegacyCli()")
            .substringBefore("private fun purgeLegacyCliCursors")
        assertTrue(body.contains("""db.delete("messages", "source=?", arrayOf(LEGACY_CLI_SOURCE))"""))
        assertTrue(body.contains("""db.delete("sessions", "source=?", arrayOf(LEGACY_CLI_SOURCE))"""))
        assertTrue(body.contains("""db.delete("sync_cursors", "source=?", arrayOf(LEGACY_CLI_SOURCE))"""))
        assertTrue("a v2 database has no sync_cursors table", body.contains("runCatching"))
        assertTrue("the index is rebuilt only when rows went away", body.contains("if (deletedMessages > 0) rebuildFts(db)"))
        assertFalse("LIKE cannot express a NUL separator", body.contains("LIKE"))
    }
}
