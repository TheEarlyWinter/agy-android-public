package com.example.agyandroid.compose

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.agyandroid.compose.data.LocalCache
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Local full-text search on a real Android SQLite: the v2 schema really
 * carries the (source, cid, seq) index and an FTS4 (not FTS5) table, the
 * LIKE channel answers on builds without the FTS module, hits carry a
 * highlight that indexes their own snippet, and `%` / `_` are literals.
 */
@RunWith(AndroidJUnit4::class)
class LocalCacheSearchTest {

    private val desktopCid = "aaaaaaaa-1111-2222-3333-444444444444"
    private val otherCid = "bbbbbbbb-5555-6666-7777-888888888888"

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun message(
        seq: Long,
        text: String,
        thought: String = "",
        role: Role = Role.Assistant
    ) = Message(id = "m-$seq", role = role, text = text, thought = thought, seq = seq)

    /**
     * `saveMessagesAndCursor` commits before it returns, so the search that
     * follows never races the serial writer coroutine.
     */
    private suspend fun seed(cache: LocalCache, source: Source, cid: String, msgs: List<Message>) {
        val newest = msgs.maxOf { it.seq }
        check(cache.saveMessagesAndCursor(source, cid, msgs, cursorSeq = newest))
    }

    private fun openCacheDb(): SQLiteDatabase {
        val ctx = context()
        var path = ctx.getDatabasePath(CACHE_DB).path
        if (!java.io.File(path).exists()) {
            val only = ctx.databaseList().firstOrNull { it.endsWith(".db") }
            assertTrue("no cache database in ${ctx.databaseList().toList()}", only != null)
            path = ctx.getDatabasePath(only!!).path
        }
        return SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
    }

    /** Best effort: pin one instance to the LIKE channel. Harmless if blocked. */
    private fun forceLikeOnly(cache: LocalCache) {
        runCatching {
            val field = LocalCache::class.java.getDeclaredField("ftsAvailable")
            field.isAccessible = true
            field.setBoolean(cache, false)
        }
    }

    private fun masterSql(db: SQLiteDatabase, name: String): String? =
        db.rawQuery("SELECT sql FROM sqlite_master WHERE name=?", arrayOf(name)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun indexNames(db: SQLiteDatabase): List<String> =
        db.rawQuery("PRAGMA index_list(messages)", null).use { cursor ->
            val out = mutableListOf<String>()
            val nameAt = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) out += cursor.getString(nameAt) ?: ""
            out
        }

    @Test
    fun schemaV2CarriesTheSearchIndexAndFts4Table() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        seed(cache, Source.Desktop, desktopCid, listOf(message(1, "任意内容")))

        val db = openCacheDb()
        try {
            assertEquals(2, db.version)
            assertTrue(
                "missing search index, have ${indexNames(db)}",
                indexNames(db).contains("idx_messages_source_cid_seq")
            )
            // The module is optional on vendor builds: when the table does
            // exist it must be FTS4, and v1's dead FTS5 table must be gone.
            assertNull("v1 FTS5 table survived the upgrade", masterSql(db, "messages_fts"))
            val fts = masterSql(db, "messages_fts4")
            if (fts != null) {
                assertTrue("expected fts4, got: $fts", fts.contains("fts4"))
                assertFalse("expected no fts5, got: $fts", fts.contains("fts5"))
            }
        } finally {
            db.close()
        }
        cache.clear()
    }

    @Test
    fun likeChannelFindsFragmentsAndThoughtText() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        seed(
            cache, Source.Desktop, desktopCid,
            listOf(
                message(1, "the quick brown fox jumps over the lazy dog"),
                // Only inside the reasoning text, never in the body.
                message(2, "no visible match here", thought = "只有推理里有这个词：深空灯塔"),
                message(3, "completely unrelated line")
            )
        )
        // FTS phrase search cannot match a mid-token fragment nor an
        // unsegmented CJK run: both must still come back through LIKE.
        forceLikeOnly(cache)
        assertEquals(listOf(1L), cache.searchGlobal("uick bro").map { it.seq })
        assertEquals(listOf(2L), cache.searchGlobal("深空灯塔").map { it.seq })
        assertEquals(listOf(1L), cache.searchGlobal("LAZY DOG").map { it.seq })
        assertTrue(cache.searchGlobal("zzz-not-here").isEmpty())

        // Same channel without the reflection: the fragment path still works
        // for a fresh instance that may have FTS4 available.
        val fresh = LocalCache(context())
        assertEquals(listOf(1L), fresh.searchGlobal("uick bro").map { it.seq })
        cache.clear()
    }

    @Test
    fun hitsCarryAHighlightThatIndexesTheirOwnSnippet() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        val body = "x".repeat(120) + "本地缓存检索" + "y".repeat(120)
        seed(cache, Source.Desktop, desktopCid, listOf(message(7, body, role = Role.User)))

        val hit = cache.searchGlobal("本地缓存检索").single()
        assertEquals(Source.Desktop, hit.source)
        assertEquals(desktopCid, hit.cid)
        assertEquals(7L, hit.seq)
        assertEquals("m-7", hit.messageId)
        assertEquals("user", hit.role)
        assertEquals("本地缓存检索", hit.snippet.substring(hit.matchStart, hit.matchEnd))
        assertTrue(hit.snippet.startsWith("\u2026"))
        assertTrue(hit.snippet.endsWith("\u2026"))
        cache.clear()
    }

    @Test
    fun searchGlobalSpansConversationsNewestFirst() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        seed(
            cache, Source.Desktop, desktopCid,
            listOf(message(1, "缓存预热"), message(2, "缓存清理"), message(3, "缓存命中"))
        )
        seed(
            cache, Source.Desktop, otherCid,
            listOf(message(5, "CLI 的缓存讨论"), message(6, "CLI 缓存结论"))
        )

        val hits = cache.searchGlobal("缓存")
        assertEquals(listOf(6L, 5L, 3L, 2L, 1L), hits.map { it.seq })
        assertEquals(2, hits.map { it.cid }.distinct().size)
        assertTrue(hits.any { it.source == Source.Desktop && it.cid == otherCid })
        assertTrue(hits.any { it.source == Source.Desktop && it.cid == desktopCid })

        // A limit is honoured on the newest rows first.
        assertEquals(listOf(6L, 5L), cache.searchGlobal("缓存", limit = 2).map { it.seq })
        cache.clear()
    }

    @Test
    fun searchInConversationStaysInItsConversation() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        seed(cache, Source.Desktop, desktopCid, listOf(message(1, "缓存 A"), message(2, "缓存 B")))
        seed(cache, Source.Desktop, otherCid, listOf(message(9, "缓存 C")))

        val scoped = cache.searchInConversation(Source.Desktop, desktopCid, "缓存")
        assertEquals(listOf(2L, 1L), scoped.map { it.seq })
        assertTrue(scoped.all { it.source == Source.Desktop && it.cid == desktopCid })

        assertEquals(
            listOf(9L),
            cache.searchInConversation(Source.Desktop, otherCid, "缓存").map { it.seq }
        )
        // A conversation with no rows answers empty instead of borrowing the
        // other conversation's hits.
        assertTrue(
            cache.searchInConversation(Source.Desktop, "no-such-conversation", "缓存").isEmpty()
        )
        cache.clear()
    }

    @Test
    fun percentAndUnderscoreAreLiterals() = runBlocking {
        val cache = LocalCache(context())
        cache.clear()
        seed(
            cache, Source.Desktop, desktopCid,
            listOf(
                message(1, "磁盘占用 100% 就清理"),
                message(2, "磁盘占用 1000 就清理"),
                message(3, "字段 a_c 是旧名"),
                message(4, "字段 abc 是新名")
            )
        )
        forceLikeOnly(cache)
        // `%` is not "match everything": only the row holding a literal `%`.
        val percent = cache.searchGlobal("%").single()
        assertEquals(1L, percent.seq)
        assertEquals("%", percent.snippet.substring(percent.matchStart, percent.matchEnd))
        // …and it stays a literal inside a longer query.
        val hundred = cache.searchGlobal("100%").single()
        assertEquals(1L, hundred.seq)
        assertEquals("100%", hundred.snippet.substring(hundred.matchStart, hundred.matchEnd))
        // `_` is not "any single character".
        val under = cache.searchGlobal("a_c")
        assertEquals(listOf(3L), under.map { it.seq })

        // The legacy entry point reads the same two channels.
        assertEquals(listOf(2L, 1L), cache.searchMessages("磁盘占用").map { it.seq })
        cache.clear()
    }

    private companion object {
        /** The cache file name behind [LocalCache]; only used to inspect it. */
        const val CACHE_DB = "agy-local-cache.db"
    }
}
