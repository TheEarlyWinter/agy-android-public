package com.example.agyandroid.compose

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.agyandroid.compose.data.LocalCache
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.syncCursorKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A01 on a real Android SQLite: no-cursor and cursor pages, per-source
 * isolation, and read-back through a fresh LocalCache instance over the
 * same database file (the offline cold-start path).
 */
@RunWith(AndroidJUnit4::class)
class LocalCacheInstrumentedTest {

    private fun msg(seq: Long) = Message(
        id = "m-$seq", role = Role.Assistant, text = "消息$seq", seq = seq
    )

    private suspend fun awaitTotal(cache: LocalCache, source: Source, cid: String, want: Int) {
        var total = -1
        var waitedMs = 0L
        while (waitedMs < 5000) {
            total = cache.loadMessages(source, cid, beforeSeq = 0, limit = 1).second
            if (total == want) return
            delay(50)
            waitedMs += 50
        }
        throw AssertionError("cache total $total never reached $want")
    }

    @Test
    fun noCursorAndCursorPagesReadRealSqlite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = LocalCache(context)
        cache.clear()
        val cid = "11111111-2222-3333-4444-555555555555"
        cache.saveMessages(Source.Desktop, cid, (1L..5L).map { msg(it) })
        awaitTotal(cache, Source.Desktop, cid, 5)

        // No cursor, limit 2 -> newest two, ascending.
        val (tail, total) = cache.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 2)
        assertEquals(listOf(4L, 5L), tail.map { it.seq })
        assertEquals(5, total)

        // Cursor page.
        val (older, _) = cache.loadMessages(Source.Desktop, cid, beforeSeq = 4, limit = 2)
        assertEquals(listOf(2L, 3L), older.map { it.seq })

        // A second conversation reusing the same seq numbers never bleeds
        // across: the primary key is (source, cid, seq).
        val otherCid = "99999999-2222-3333-4444-555555555555"
        cache.saveMessages(Source.Desktop, otherCid, (1L..3L).map { msg(it).copy(text = "B$it") })
        awaitTotal(cache, Source.Desktop, otherCid, 3)
        assertEquals(5, cache.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 1).second)
        assertEquals(
            "B3",
            cache.loadMessages(Source.Desktop, otherCid, beforeSeq = 0, limit = 1).first.single().text
        )

        // "Restart": a fresh instance over the same file sees the cache.
        val reopened = LocalCache(context)
        val (afterRestart, _) = reopened.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 2)
        assertEquals(listOf(4L, 5L), afterRestart.map { it.seq })
        cache.clear()
    }

    @Test
    fun replaceConversationAndEpochFenceOnRealSqlite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = LocalCache(context)
        cache.clear()
        val cid = "22222222-3333-4444-5555-666666666666"

        // 350-message history + cursor committed atomically.
        check(cache.saveMessagesAndCursor(Source.Desktop, cid, (1L..350L).map { msg(it) }, cursorSeq = 350))
        awaitTotal(cache, Source.Desktop, cid, 350)
        assertEquals(350L, cache.syncCursor(Source.Desktop, cid))

        // History reset: whole conversation replaced with a short one;
        // old tail and old cursor vanish in the same commit.
        check(cache.replaceConversation(Source.Desktop, cid, (1L..5L).map { msg(it) }, cursorSeq = 5))
        val (afterReset, total) = cache.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 400)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), afterReset.map { it.seq })
        assertEquals(5, total)
        assertEquals(5L, cache.syncCursor(Source.Desktop, cid))

        // Restart read-back sees only the new timeline.
        val reopened = LocalCache(context)
        assertEquals(5, reopened.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 400).second)

        // Epoch fence: a write captured under the old epoch is dropped
        // when the writer reaches it; a current-epoch write after it
        // lands (queue order makes the assertion deterministic).
        val staleEpoch = cache.currentWriteEpoch()
        cache.bumpWriteEpoch()
        cache.saveMessages(Source.Desktop, cid, listOf(msg(999)), epochAtCall = staleEpoch)
        cache.saveMessages(Source.Desktop, cid, listOf(msg(6)))
        awaitTotal(cache, Source.Desktop, cid, 6)
        val seqs = cache.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 400).first.map { it.seq }
        assertTrue("stale-epoch write resurfaced: $seqs", 999L !in seqs)
        assertTrue(6L in seqs)
        cache.clear()
    }

    /**
     * The upgrade path: a device that ran the two-source build has `cli`
     * sessions, messages and a coverage cursor in the cache file. After the
     * one-shot purge only the `desktop` rows remain, and the full-text index
     * no longer answers for the removed text.
     *
     * The legacy rows are written through a second connection, exactly as
     * the old build would have left them: this build has no API that can
     * create a `cli` row any more.
     */
    @Test
    fun purgingTheRetiredSourceLeavesDesktopRowsUntouched() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = LocalCache(context)
        cache.clear()

        val desktopCid = "dddddddd-1111-2222-3333-444444444444"
        val cliCid = "eeeeeeee-5555-6666-7777-888888888888"

        // Both halves written through a second connection, so the state is
        // exactly what a previous install left behind — no writer-queue race.
        val path = context.getDatabasePath("agy-local-cache.db").path
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            for ((src, cid, title) in listOf(
                Triple("desktop", desktopCid, "桌面会话"),
                Triple("cli", cliCid, "CLI 会话")
            )) {
                raw.execSQL(
                    "INSERT OR REPLACE INTO sessions(source,cid,title,cwd,updated_ms," +
                        "last_assistant_at,pending,accessed_ms) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(src, cid, title, "", 1L, 1L, 0L, 1L)
                )
                raw.execSQL(
                    "INSERT OR REPLACE INTO messages(source,cid,seq,id,role,text,thought,raw)" +
                        " VALUES(?,?,1,'c1','assistant',?,'','{}')",
                    arrayOf(src, cid, if (src == "cli") "CLI幽灵记录" else "桌面记录")
                )
                raw.execSQL(
                    "INSERT OR REPLACE INTO kv_meta(key,value) VALUES(?, '1')",
                    arrayOf(syncCursorKey(src, cid))
                )
            }
        }
        assertEquals(1, cache.loadMessages(Source.Desktop, desktopCid, beforeSeq = 0, limit = 9).second)
        // Sanity: the ghost is really in the index before the purge.
        assertTrue(cache.searchGlobal("CLI幽灵记录").isNotEmpty())

        val deleted = cache.purgeLegacyCli()
        assertEquals("one legacy message row went away", 1, deleted)

        // Desktop rows: exactly what they were.
        assertEquals(desktopCid, cache.loadSessions(Source.Desktop).single().cid)
        assertEquals(1, cache.loadMessages(Source.Desktop, desktopCid, beforeSeq = 0, limit = 9).second)
        assertEquals(1L, cache.syncCursor(Source.Desktop, desktopCid))
        assertTrue(cache.searchGlobal("桌面记录").isNotEmpty())
        // The ghost is gone from search, sessions and the coverage cursors.
        assertTrue(cache.searchGlobal("CLI幽灵记录").isEmpty())
        assertEquals(1, cache.loadSessions(Source.Desktop).size)
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.rawQuery("SELECT COUNT(*) FROM messages WHERE source='cli'", null).use {
                it.moveToFirst()
                assertEquals(0, it.getInt(0))
            }
            raw.rawQuery("SELECT COUNT(*) FROM kv_meta WHERE key=?", arrayOf(syncCursorKey("cli", cliCid))).use {
                it.moveToFirst()
                assertEquals("the cli coverage cursor must be gone", 0, it.getInt(0))
            }
        }
        // A second run finds nothing left to do.
        assertEquals(0, cache.purgeLegacyCli())
        cache.clear()
    }
}
