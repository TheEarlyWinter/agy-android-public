package com.example.agyandroid.compose.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The whole-cache ceiling, as the old app's 64 MiB spec default. */
const val LOCAL_CACHE_BYTES: Long = 64L shl 20

/** kv_meta key of the device id owning this cache (A16 identity stamp). */
const val OWNER_KEY = "owner_device_id"

/**
 * Display size for the cache about to be shown: an emptied cache (every
 * table at zero rows, e.g. right after the settings one-tap clear) reads
 * exactly 0 B even though the empty schema file still occupies a few
 * pages on disk. Any row at all shows the real footprint.
 */
fun displayCacheSize(rawBytes: Long, sessions: Int, messages: Int, meta: Int): Long =
    if (sessions == 0 && messages == 0 && meta == 0) 0L else rawBytes

/**
 * Selection + args for one [LocalCache.loadMessages] page. The cursor
 * clause is only appended when there IS a cursor: folding it into one
 * `(?<=0 OR seq<?)` expression breaks the no-cursor case on Android
 * SQLite, where every selectionArg binds as TEXT — the text `'0'` never
 * compares `<=` the integer 0, and `seq < '0'` (column affinity converts
 * the arg to 0) matches nothing, so a cold start read back zero cached
 * messages. Kept pure so the JVM tests pin the exact SQL shape.
 */
fun messagesPageQuery(sourceWire: String, cid: String, beforeSeq: Long): Pair<String, Array<String>> =
    if (beforeSeq > 0) {
        "source=? AND cid=? AND seq<?" to arrayOf(sourceWire, cid, beforeSeq.toString())
    } else {
        "source=? AND cid=?" to arrayOf(sourceWire, cid)
    }

/** kv_meta key holding one conversation's verified sync-coverage cursor. */
fun syncCursorKey(sourceWire: String, cid: String): String = "sync_cursor\u0000$sourceWire\u0000$cid"

/**
 * Which of [keys] are the retired CLI source's coverage cursors, i.e.
 * `sync_cursor\0cli\0…`. Pure and byte-exact on purpose: the separator is a
 * NUL, and SQLite's LIKE truncates both pattern and haystack at the first
 * NUL (`char(0)` evaluates to an empty string), so a `LIKE 'sync_cursor'||
 * char(0)||'cli'||char(0)||'%'` DELETE matched the *desktop* rows too —
 * measured on sqlite 3.50.6. Selecting the keys here and deleting them by
 * exact value cannot touch another source's row.
 */
fun legacyCliCursorKeys(keys: Sequence<String>): List<String> {
    val prefix = "sync_cursor\u0000$LEGACY_CLI_SOURCE\u0000"
    return keys.filter { it.startsWith(prefix) }.toList()
}

// ---------------------------------------------------------------------------
// v1.5.0 (F5b): a cached session row also carries the phone's pin, alias and
// archive flag, so a cold start paints the same list the host last showed —
// offline included. The v4 ALTER set is a pure function for the same reason
// [timelineVersionAlterSql] is: a plain JVM test can pin it without an
// Android SQLite build.
// ---------------------------------------------------------------------------

/** Column names of the three v4 metadata columns on the sessions table. */
const val SESSION_META_PINNED = "pinned"
const val SESSION_META_CUSTOM_TITLE = "custom_title"
const val SESSION_META_ARCHIVED = "archived"

/** Fresh-install (v4) schema of the cached session list. */
const val SESSIONS_TABLE_FULL_SQL: String =
    "CREATE TABLE IF NOT EXISTS sessions (" +
        "source TEXT NOT NULL, cid TEXT NOT NULL, title TEXT, cwd TEXT, " +
        "updated_ms INTEGER, last_assistant_at INTEGER, pending INTEGER, " +
        "pinned INTEGER NOT NULL DEFAULT 0, custom_title TEXT NOT NULL DEFAULT '', " +
        "archived INTEGER NOT NULL DEFAULT 0, accessed_ms INTEGER, " +
        "PRIMARY KEY(source, cid))"

const val SESSION_PINNED_ALTER_SQL: String =
    "ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"
const val SESSION_CUSTOM_TITLE_ALTER_SQL: String =
    "ALTER TABLE sessions ADD COLUMN custom_title TEXT NOT NULL DEFAULT ''"
const val SESSION_ARCHIVED_ALTER_SQL: String =
    "ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0"

/**
 * The v3 -> v4 ALTERs the sessions table still needs, in table order.
 *
 * An EMPTY [existingColumns] means the table itself is absent (a cache
 * repaired by hand, an upgrade interrupted before the create ran): there is
 * nothing to alter, and the caller creates the full table instead — an ALTER
 * against a missing table is exactly the "no such table" upgrade failure
 * this signature exists to prevent. Each column lands NOT NULL with a
 * default, so rows cached by v1.4.1 stay readable and simply read as "not
 * pinned, no alias, not archived".
 */
fun sessionMetaAlterSqls(existingColumns: Set<String>): List<String> {
    if (existingColumns.isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    if (SESSION_META_PINNED !in existingColumns) out += SESSION_PINNED_ALTER_SQL
    if (SESSION_META_CUSTOM_TITLE !in existingColumns) out += SESSION_CUSTOM_TITLE_ALTER_SQL
    if (SESSION_META_ARCHIVED !in existingColumns) out += SESSION_ARCHIVED_ALTER_SQL
    return out
}

/** The three v4 columns, as the migration verifies them afterwards. */
fun sessionMetaColumns(): Set<String> =
    setOf(SESSION_META_PINNED, SESSION_META_CUSTOM_TITLE, SESSION_META_ARCHIVED)

/**
 * One [SessionSummary] out of a cached sessions row. The flag columns read
 * back as 0 / NULL for anything the old build wrote, which is exactly the
 * "normal, host-titled, not archived" row they used to be.
 */
fun cachedSessionSummary(
    source: Source,
    cid: String,
    title: String,
    cwd: String,
    updatedMs: Long,
    lastAssistantAt: Long,
    pending: Boolean,
    pinnedFlag: Int,
    customTitleValue: String?,
    archivedFlag: Int
): SessionSummary = SessionSummary(
    cid = cid,
    source = source.wire,
    title = title,
    cwd = cwd,
    updatedMs = updatedMs,
    lastAssistantAt = lastAssistantAt,
    pending = pending,
    pinned = pinnedFlag != 0,
    customTitle = customTitleValue.orEmpty(),
    archived = archivedFlag != 0
)

/**
 * One search hit: the conversation it belongs to, the message identity the
 * UI already keys rows by, and the excerpt around the first hit with the
 * highlight range inside [snippet] (`[matchStart, matchEnd)`, end exclusive).
 */
data class MessageSearchHit(
    val source: Source,
    val cid: String,
    val seq: Long,
    val messageId: String,
    /** The wire role of the stored message: "user"/"assistant"/… */
    val role: String,
    val snippet: String,
    val matchStart: Int,
    val matchEnd: Int
)

/** LIKE escape character; `%` `_` and itself are escaped in patterns. */
private const val LIKE_ESCAPE = '\\'

/**
 * The messages-table index added by schema v2: search orders by seq and
 * every scoped query filters (source, cid) first.
 */
private const val MESSAGES_SEARCH_INDEX_SQL =
    "CREATE INDEX IF NOT EXISTS idx_messages_source_cid_seq ON messages(source, cid, seq)"

/**
 * FTS4 over the two searchable columns of `messages`, as an external
 * content table: the index stores no copy of the text, `rowid` doubles as
 * the docid, and `rebuild` re-reads the content table to align them.
 * FTS4 (not FTS5) because a real device's SQLite build shipped without the
 * fts5 module, where every FTS5 statement failed with "no such table".
 */
private const val FTS_TABLE = "messages_fts4"

private const val FTS_CREATE_SQL = "CREATE VIRTUAL TABLE IF NOT EXISTS $FTS_TABLE " +
    "USING fts4(content='messages', text, thought)"

private const val FTS_REBUILD_SQL = "INSERT INTO $FTS_TABLE($FTS_TABLE) VALUES('rebuild')"

/**
 * Audit A08 decision (measured, do not re-attempt blindly): trigger-based
 * incremental maintenance for this external-content FTS4 table was
 * prototyped and REJECTED with evidence — on the desktop SQLite used
 * for validation (3.49.1), the FTS4 'delete' command fails with
 * SQLITE_ERROR both inside AFTER/BEFORE DELETE and UPDATE triggers and
 * as an application-level insert, on external-content AND plain FTS4
 * tables alike, while 'rebuild' works; INSERT OR REPLACE additionally
 * leaves the replaced doc as a ghost (conflict deletes do not fire
 * DELETE triggers there). Whether Android's newer SQLite (3.50.6)
 * behaves differently is unverifiable in a JVM-only environment, so
 * the proven rebuild-after-write discipline stays. Revisit only with
 * an on-device/emulator probe of the delete command. The eviction
 * batching below (logical-size loop, one reclaim pass) is independent
 * of this and does ship.
 */

/** The dead v1 index; dropped on upgrade so it stops erroring on write. */
private const val LEGACY_FTS_TABLE = "messages_fts"

/** The honest outcome of a cache clear (audit A11), per layer. */
internal suspend fun identityWipeSucceeded(clear: suspend () -> CacheClearResult): Boolean =
    clear() == CacheClearResult.Success

enum class CacheClearResult {
    Success,
    PartialFailure,
    Failure
}

/**
 * The settings toast for one clear attempt (audit A11): the durable
 * result decides first (a failed wipe must never claim success), then
 * the image layers. Report maintenance failures separately.
 */
fun cacheClearMessage(db: CacheClearResult, memOk: Boolean, diskOk: Boolean): String = when {
    db == CacheClearResult.Failure -> "本地缓存清理失败，请重试"
    !memOk || !diskOk -> "历史缓存已清理，部分图片缓存清理失败"
    db == CacheClearResult.PartialFailure -> "历史已清理，索引或空间回收未完成"
    else -> "本地缓存已清空"
}

/**
 * The phone's offline-first store: sessions and messages in a private
 * SQLite file (WAL journal, FTS4 index when the build has it), written
 * through one serial writer coroutine so the UI thread never waits on
 * disk. It holds display data only — never credentials, keys or signatures.
 */
class LocalCache(context: Context) {

    /**
     * FTS4 is optional at runtime: a vendor SQLite without the fts4 module
     * fails the create/rebuild/query. The first such failure drops this to
     * false for the life of the instance and search stays on the LIKE
     * channel, so a broken build never floods logcat once per write.
     */
    @Volatile
    private var ftsAvailable = true

    private val helper = CacheDb(context.applicationContext) { ftsAvailable = false }
    private val dbPath: String = helper.writableDatabase.path

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1)
    )

    /**
     * Identity fencing for queued writes (A16, round 2): every write
     * captures (boundOwner, writeEpoch) at CALL time and re-checks at
     * EXECUTION time (the writer queue is asynchronous). Unpair/rebind
     * bumps the epoch synchronously, so writes queued by the old
     * identity can never resurrect its rows after the wipe.
     */
    @Volatile
    private var boundOwner: String? = null

    @Volatile
    private var writeEpoch: Long = 0

    fun bindOwner(deviceId: String?) {
        boundOwner = deviceId
    }

    @Synchronized fun bumpWriteEpoch() {
        writeEpoch++
    }

    fun currentWriteEpoch(): Long = writeEpoch

    /** The (owner, epoch) fence an operation captures at its START (A16 round 4). */
    fun captureWriteFence(): Pair<String?, Long> = boundOwner to writeEpoch

    private fun writeAllowed(ownerAtCall: String?, epochAtCall: Long): Boolean =
        epochAtCall == writeEpoch &&
            (ownerAtCall == null || boundOwner == null || ownerAtCall == boundOwner)

    private fun fencedWrite(owner: String?, epoch: Long, block: (SQLiteDatabase) -> Unit) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (!writeAllowed(owner, epoch)) return
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun enqueue(block: () -> Unit) {
        writerScope.launch { block() }
    }

    private suspend fun <T> read(block: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) { block(helper.readableDatabase) }

    /** Upserts one source's session list (async on the writer). */
    fun saveSessions(
        source: Source,
        rows: List<SessionSummary>,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch
    ) {
        if (rows.isEmpty()) return
        val copy = rows.toList()
        enqueue {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
            val db = helper.writableDatabase
            val now = System.currentTimeMillis()
            db.beginTransaction()
            try {
                if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
                for (row in copy) {
                    val values = ContentValues().apply {
                        put("source", source.wire)
                        put("cid", row.cid)
                        put("title", row.title)
                        put("cwd", row.cwd)
                        put("updated_ms", row.updatedMs)
                        put("last_assistant_at", row.lastAssistantAt)
                        put("pending", if (row.pending) 1 else 0)
                        // v4 (F5b): the phone's metadata rides in the same row,
                        // so a cold start shows the archived list the host had.
                        put(SESSION_META_PINNED, if (row.pinned) 1 else 0)
                        put(SESSION_META_CUSTOM_TITLE, row.customTitle)
                        put(SESSION_META_ARCHIVED, if (row.archived) 1 else 0)
                        put("accessed_ms", now)
                    }
                    db.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            evictIfNeeded(db, ownerAtCall, epochAtCall)
        }
    }

    /**
     * v1.5.0 (F5b): persists one cached row's pin / alias / archive.
     *
     * A targeted UPDATE, never a REPLACE: it must not depend on the rest of
     * the row being at hand, and the optimistic write happens while the row
     * already exists in the cache. A cid that was never cached updates 0
     * rows — the in-memory list already shows it, and the next /sessions
     * refresh writes the whole row. Reads as a no-op after a clear, so a
     * late optimistic write can never resurrect a wiped cache entry.
     */
    fun saveSessionMeta(
        source: Source,
        cid: String,
        pinned: Boolean,
        customTitle: String,
        archived: Boolean,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch
    ) {
        if (cid.isEmpty()) return
        enqueue {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
            val values = ContentValues().apply {
                put(SESSION_META_PINNED, if (pinned) 1 else 0)
                put(SESSION_META_CUSTOM_TITLE, customTitle)
                put(SESSION_META_ARCHIVED, if (archived) 1 else 0)
            }
            runCatching {
                fencedWrite(ownerAtCall, epochAtCall) { it.update(
                    "sessions", values, "source=? AND cid=?", arrayOf(source.wire, cid)
                ) }
            }
        }
    }

    /** Reads one source's cached list, pending first then newest. */
    suspend fun loadSessions(source: Source): List<SessionSummary> = read { db ->
        val out = mutableListOf<SessionSummary>()
        db.query(
            "sessions",
            arrayOf(
                "cid", "title", "cwd", "updated_ms", "last_assistant_at", "pending",
                SESSION_META_PINNED, SESSION_META_CUSTOM_TITLE, SESSION_META_ARCHIVED
            ),
            "source=?", arrayOf(source.wire), null, null,
            "pending DESC, updated_ms DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += cachedSessionSummary(
                    source = source,
                    cid = cursor.getString(0) ?: "",
                    title = cursor.getString(1) ?: "",
                    cwd = cursor.getString(2) ?: "",
                    updatedMs = cursor.getLong(3),
                    lastAssistantAt = cursor.getLong(4),
                    pending = cursor.getInt(5) != 0,
                    pinnedFlag = cursor.getInt(6),
                    customTitleValue = cursor.getString(7),
                    archivedFlag = cursor.getInt(8)
                )
            }
        }
        out
    }

    private fun insertMessages(db: SQLiteDatabase, source: Source, cid: String, sequenced: List<Message>) {
        for (message in sequenced) {
            val raw = BridgeJson.encodeToString(Message.serializer(), message)
            val values = ContentValues().apply {
                put("source", source.wire)
                put("cid", cid)
                put("seq", message.seq)
                put("id", message.id)
                put("role", roleWire(message.role))
                put("text", message.text)
                put("thought", message.thought)
                put("raw", raw)
            }
            db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun putSyncCursor(db: SQLiteDatabase, source: Source, cid: String, seq: Long) {
        val values = ContentValues().apply {
            put("key", syncCursorKey(source.wire, cid))
            put("value", seq.toString())
        }
        db.insertWithOnConflict("kv_meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Records the Seq numbering this conversation's cached rows came from
     * (phase 11). Only ever written inside the same transaction that
     * establishes those rows, so the version can never claim a numbering
     * the rows do not actually belong to.
     */
    private fun putTimelineVersion(db: SQLiteDatabase, source: Source, cid: String, version: Int) {
        val values = ContentValues().apply {
            put("source", source.wire)
            put("cid", cid)
            put("timeline_version", version)
        }
        db.insertWithOnConflict("sync_cursors", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * The Seq numbering last recorded for this conversation, or null when
     * no build ever recorded one (a cache written by v1.3.0 or older).
     * Null is deliberately distinct from a recorded 0: null means "unknown,
     * must be re-established", while 0 is a value a host actually reported.
     */
    suspend fun timelineVersion(source: Source, cid: String): Int? = read { db ->
        readTimelineVersion(db, source, cid)
    }

    private fun readTimelineVersion(db: SQLiteDatabase, source: Source, cid: String): Int? =
        runCatching {
            db.query(
                "sync_cursors", arrayOf("timeline_version"), "source=? AND cid=?",
                arrayOf(source.wire, cid), null, null, null, "1"
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
        }.getOrNull()

    /** Persists a conversation's timeline_version on its own (no rows shipped). */
    suspend fun setTimelineVersion(
        source: Source, cid: String, version: Int,
        ownerAtCall: String? = boundOwner, epochAtCall: Long = writeEpoch
    ) = withContext(Dispatchers.IO) {
        if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext
        fencedWrite(ownerAtCall, epochAtCall) { putTimelineVersion(it, source, cid, version) }
        Unit
    }

    /** Upserts seq-bearing bridge messages (async); advances the seq cursor. */
    fun saveMessages(
        source: Source,
        cid: String,
        msgs: List<Message>,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch
    ) {
        val sequenced = msgs.filter { it.seq > 0 }
        if (sequenced.isEmpty()) return
        enqueue {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
                insertMessages(db, source, cid, sequenced)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            rebuildFts(db)
            // Reading a conversation counts as access for LRU eviction.
            val touch = ContentValues().apply { put("accessed_ms", System.currentTimeMillis()) }
            db.update("sessions", touch, "source=? AND cid=?", arrayOf(source.wire, cid))
            evictIfNeeded(db, ownerAtCall, epochAtCall)
        }
    }

    /**
     * Messages AND their verified coverage cursor in ONE transaction
     * (A03 round 2): the cursor can never advance past durable data, and
     * a failed write keeps the original cursor. Suspends until committed;
     * returns false (writing nothing) when the identity fence rejects it.
     */
    suspend fun saveMessagesAndCursor(
        source: Source,
        cid: String,
        msgs: List<Message>,
        cursorSeq: Long,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch,
        // When supplied, check the cursor inside the same transaction as
        // the messages. A competing fetch/reset must not be overwritten.
        expectedCursor: CursorExpectation? = null,
        // Phase 11: the Seq numbering these rows belong to, committed with
        // them (null = leave the recorded version untouched).
        timelineVersion: Int? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext false
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext false
            if (expectedCursor != null && readCursor(db, source, cid) != expectedCursor.value) return@withContext false
            insertMessages(db, source, cid, msgs.filter { it.seq > 0 })
            putSyncCursor(db, source, cid, cursorSeq)
            timelineVersion?.let { putTimelineVersion(db, source, cid, it) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        rebuildFts(db)
        val touch = ContentValues().apply { put("accessed_ms", System.currentTimeMillis()) }
        db.update("sessions", touch, "source=? AND cid=?", arrayOf(source.wire, cid))
        evictIfNeeded(db, ownerAtCall, epochAtCall)
        true
    }

    /**
     * Whole-conversation replacement + cursor in one transaction (A03
     * history reset): old-timeline rows are deleted in the SAME commit
     * as the new rows and cursor land, so a crash or failure mid-way
     * keeps the original data and cursor intact instead of a torn mix.
     * Returns false (writing nothing) when the identity fence rejects it.
     */
    suspend fun replaceConversation(
        source: Source,
        cid: String,
        msgs: List<Message>,
        cursorSeq: Long,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch,
        // When supplied, check the cursor inside the same transaction as
        // the messages. A competing fetch/reset must not be overwritten.
        expectedCursor: CursorExpectation? = null,
        // Phase 11: the numbering the replacement rows belong to. It lands
        // in the same commit that deletes the old timeline, so a crash can
        // never leave new rows labelled with the old version (or the
        // reverse).
        timelineVersion: Int? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext false
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext false
            if (expectedCursor != null && readCursor(db, source, cid) != expectedCursor.value) return@withContext false
            db.delete("messages", "source=? AND cid=?", arrayOf(source.wire, cid))
            insertMessages(db, source, cid, msgs.filter { it.seq > 0 })
            putSyncCursor(db, source, cid, cursorSeq)
            timelineVersion?.let { putTimelineVersion(db, source, cid, it) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        rebuildFts(db)
        evictIfNeeded(db, ownerAtCall, epochAtCall)
        true
    }

    /**
     * The newest [limit] messages with seq < [beforeSeq] (<= 0 means from
     * the end), oldest first, plus the stored total.
     */
    suspend fun loadMessages(
        source: Source,
        cid: String,
        beforeSeq: Long = 0,
        limit: Int = 80
    ): Pair<List<Message>, Int> = read { db ->
        val effectiveLimit = if (limit > 0) limit else 80
        val messages = mutableListOf<Message>()
        val (selection, args) = messagesPageQuery(source.wire, cid, beforeSeq)
        db.query(
            "messages", arrayOf("raw"),
            selection, args,
            null, null, "seq DESC", effectiveLimit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val raw = cursor.getString(0) ?: continue
                val message = runCatching { BridgeJson.decodeFromString<Message>(raw) }.getOrNull()
                    ?: continue
                // A seq-0 row is never history (see LocalEcho.kt): it is a
                // leftover optimistic echo that the delete pass is about to
                // remove. Seeding it would pin the bubble to the bottom of
                // the chat on every cold start — the v1.4.0 ghost bubble.
                if (message.seq <= 0L) continue
                messages += message
            }
        }
        messages.sortBy { it.seq }
        var total = 0
        db.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE source=? AND cid=?",
            arrayOf(source.wire, cid)
        ).use { cursor -> if (cursor.moveToFirst()) total = cursor.getInt(0) }
        enqueue {
            val touch = ContentValues().apply { put("accessed_ms", System.currentTimeMillis()) }
            helper.writableDatabase.update(
                "sessions", touch, "source=? AND cid=?", arrayOf(source.wire, cid)
            )
        }
        messages to total
    }

    /**
     * The highest seq this conversation has stored durably (0 when nothing is
     * cached). NOT the verified coverage cursor — that is [syncCursor]; this
     * is "what single rows exist", which a live frame can advance past it.
     */
    suspend fun maxSeqForConversation(source: Source, cid: String): Long = read { db ->
        // The column is `cid`, not `conversation_id` (schema v1 onwards).
        db.rawQuery(
            "SELECT COALESCE(MAX(seq),0) FROM messages WHERE source=? AND cid=?",
            arrayOf(source.wire, cid)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
    }

    /** The stored incremental cursor of one conversation (0 when none). */
    suspend fun lastSeq(source: Source, cid: String): Long = maxSeqForConversation(source, cid)

    /**
     * Durable delivery proof for one optimistic echo (v1.4.0 ghost bubble):
     * does the conversation's STORED history already carry this user text
     * above [sinceSeq], followed by a newer non-user row?
     *
     * This is the evidence the tail page cannot give: the reported zombie
     * sits at seq 1865 of 2553, so a page of the newest 80 rows never
     * contains it, and a legacy pending record (no clock) then had no legal
     * retirement at all. The cache holds the whole conversation, so the same
     * "text above the send's baseline + a step after it" test that the page
     * form does ([historyTextFollowedByStep]) works here.
     *
     * Returns null when nothing matches (the cheap common case: no pending
     * record in a conversation, or a text the host never consumed).
     */
    suspend fun cachedTextProof(
        source: Source,
        cid: String,
        text: String,
        sinceSeq: Long = 0L
    ): CachedTextProof? = read { db ->
        val (matchSql, matchArgs) = cachedTextMatchQuery(source.wire, cid, text, sinceSeq)
        val matched = db.rawQuery(matchSql, matchArgs).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        if (matched <= 0L) return@read null
        val (stepSql, stepArgs) = cachedStepAfterQuery(source.wire, cid, matched)
        val step = db.rawQuery(stepSql, stepArgs).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        CachedTextProof(matchedSeq = matched, stepSeq = step)
    }

    /**
     * Deletes one conversation's seq-0 echo rows whose clientMessageId is not
     * in [keepClientMessageIds] (v1.4.0 ghost bubble). Runs on the writer
     * queue, so callers never block the UI thread.
     *
     * `seq > 0` rows are NEVER touched: they are delivered history. Only a
     * seq-0 row can be an echo, and its `id` column holds `local:<cmid>`
     * verbatim, so the match is an exact string, not a prefix scan on `raw`.
     * Returns nothing on purpose — the durable truth is re-read from the table
     * on the next seed, so a queued delete can never mask a bug.
     */
    fun deleteLocalEchoes(
        source: Source,
        cid: String,
        keepClientMessageIds: Set<String>,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch
    ) = deleteEchoes(source, cid, keepClientMessageIds, null, ownerAtCall, epochAtCall)

    /** Deletes the seq-0 echo row of exactly one clientMessageId. */
    fun deleteLocalEcho(
        source: Source,
        cid: String,
        clientMessageId: String,
        ownerAtCall: String? = boundOwner,
        epochAtCall: Long = writeEpoch
    ) = deleteEchoes(source, cid, emptySet(), clientMessageId, ownerAtCall, epochAtCall)

    private fun deleteEchoes(
        source: Source,
        cid: String,
        keepClientMessageIds: Set<String>,
        onlyClientMessageId: String?,
        ownerAtCall: String?,
        epochAtCall: Long
    ) {
        if (onlyClientMessageId != null && onlyClientMessageId.isEmpty()) return
        enqueue {
            if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
            val db = helper.writableDatabase
            var removed = 0
            db.beginTransaction()
            try {
                if (!writeAllowed(ownerAtCall, epochAtCall)) return@enqueue
                if (onlyClientMessageId != null) {
                    removed = db.delete(
                        "messages",
                        "source=? AND cid=? AND seq<=0 AND id=?",
                        arrayOf(source.wire, cid, "$LOCAL_ECHO_ID_PREFIX$onlyClientMessageId")
                    )
                } else {
                    val stale = mutableListOf<String>()
                    db.query(
                        "messages", arrayOf("id"),
                        "source=? AND cid=? AND seq<=0",
                        arrayOf(source.wire, cid), null, null, null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(0) ?: continue
                            val cmid = id.removePrefix(LOCAL_ECHO_ID_PREFIX)
                            if (!id.startsWith(LOCAL_ECHO_ID_PREFIX)) continue
                            if (cmid.isEmpty() || cmid !in keepClientMessageIds) stale += id
                        }
                    }
                    for (id in stale) {
                        removed += db.delete(
                            "messages",
                            "source=? AND cid=? AND seq<=0 AND id=?",
                            arrayOf(source.wire, cid, id)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            // Only stale search documents can be involved (seq<=0 rows are
            // never indexed as history but the FTS rebuild is the cheap,
            // already-tested way to keep docids aligned).
            if (removed > 0) rebuildFts(db)
        }
    }

    /**
     * The verified coverage cursor: every seq in (cursor, syncedUpper]
     * has been fetched and stored by a completed incremental sync, so the
     * next sync may safely ask `since=cursor`. This is deliberately NOT
     * `MAX(seq)`: a live frame can land a newer row locally while the
     * middle of the interval is still missing, and MAX would then skip
     * the gap forever. Null when no sync has ever completed (callers fall
     * back to the legacy MAX baseline once, then persist it here).
     */
    data class CursorExpectation(val value: Long?)

    suspend fun syncCursor(source: Source, cid: String): Long? = read { db ->
        readCursor(db, source, cid)
    }

    private fun readCursor(db: SQLiteDatabase, source: Source, cid: String): Long? =
        db.query(
            "kv_meta", arrayOf("value"), "key=?",
            arrayOf(syncCursorKey(source.wire, cid)), null, null, null, "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.toLongOrNull() else null
        }

    /** The device id this cache belongs to (A16), null when unset. */
    suspend fun ownerDeviceId(): String? = read { db ->
        db.query(
            "kv_meta", arrayOf("value"), "key=?",
            arrayOf(OWNER_KEY), null, null, null, "1"
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    suspend fun setOwnerDeviceId(deviceId: String) {
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                put("key", OWNER_KEY)
                put("value", deviceId)
            }
            helper.writableDatabase.replaceOrThrow("kv_meta", null, values)
        }
    }

    /** Persists the verified coverage cursor (see [syncCursor]). */
    suspend fun setSyncCursor(
        source: Source, cid: String, seq: Long,
        ownerAtCall: String? = boundOwner, epochAtCall: Long = writeEpoch,
        onlyIfAbsent: Boolean = false
    ) = withContext(Dispatchers.IO) {
        if (!writeAllowed(ownerAtCall, epochAtCall)) return@withContext
        val values = ContentValues().apply {
            put("key", syncCursorKey(source.wire, cid))
            put("value", seq.toString())
        }
        fencedWrite(ownerAtCall, epochAtCall) { it.insertWithOnConflict(
            "kv_meta", null, values,
            if (onlyIfAbsent) SQLiteDatabase.CONFLICT_IGNORE else SQLiteDatabase.CONFLICT_REPLACE
        ) }
        Unit
    }

    /**
     * Cached-message search across every conversation, newest first.
     * See [searchHits] for the two channels behind it.
     */
    suspend fun searchGlobal(query: String, limit: Int = 80): List<MessageSearchHit> =
        searchHits(source = null, cid = null, query = query, limit = limit)

    /**
     * Cached-message search inside one conversation, newest first. Both
     * source and cid must match: the same cid can exist under both sources.
     */
    suspend fun searchInConversation(
        source: Source,
        cid: String,
        query: String,
        limit: Int = 100
    ): List<MessageSearchHit> = searchHits(source, cid, query, limit)

    /**
     * The one search engine behind [searchGlobal] and [searchInConversation].
     *
     * Two channels, and neither is required for a hit: FTS4 over
     * (text, thought) when the build has the module and the index answers,
     * else a LIKE scan. LIKE also takes over when the FTS phrase comes back
     * empty — a quoted phrase only matches whole tokens, while a user types
     * fragments ("uick bro"), and a CJK run is a single token with no
     * tokenizer at all, so the phrase channel alone would silently miss
     * Chinese. Every FTS failure flips [ftsAvailable] off for good, which
     * keeps a module-less device from erroring once per write.
     *
     * `query` is only ever bound as an argument, never spliced into SQL.
     */
    private suspend fun searchHits(
        source: Source?,
        cid: String?,
        query: String,
        limit: Int
    ): List<MessageSearchHit> {
        if (query.isBlank()) return emptyList()
        val effectiveLimit = if (limit > 0) limit else 80
        return read { db ->
            val hits = mutableListOf<MessageSearchHit>()
            for (row in searchRows(db, source, cid, query, effectiveLimit)) {
                if (hits.size >= effectiveLimit) break
                val hitSource = Source.fromWire(row.sourceWire) ?: continue
                // The body wins; a row that only matched inside its
                // reasoning text is excerpted from there instead.
                val slice = buildSearchSnippet(row.text, query)
                    ?: buildSearchSnippet(row.thought, query)
                    ?: continue
                hits += MessageSearchHit(
                    source = hitSource,
                    cid = row.cid,
                    seq = row.seq,
                    messageId = row.messageId,
                    role = row.role,
                    snippet = slice.snippet,
                    matchStart = slice.matchStart,
                    matchEnd = slice.matchEnd
                )
            }
            hits
        }
    }

    /** One `messages` row projected for search; [raw] keeps [searchMessages] alive. */
    private class SearchRow(
        val sourceWire: String,
        val cid: String,
        val seq: Long,
        val messageId: String,
        val role: String,
        val text: String,
        val thought: String,
        val raw: String
    )

    private fun searchRows(
        db: SQLiteDatabase,
        source: Source?,
        cid: String?,
        query: String,
        limit: Int
    ): List<SearchRow> {
        if (ftsAvailable) {
            val match = ftsMatchExpression(query)
            if (match != null) {
                val indexed = runCatching { queryFts(db, source, cid, match, limit) }
                    .getOrElse {
                        ftsAvailable = false
                        null
                    }
                if (indexed != null && indexed.isNotEmpty()) return indexed
            }
        }
        return queryLike(db, source, cid, query, limit)
    }

    private fun queryFts(
        db: SQLiteDatabase,
        source: Source?,
        cid: String?,
        match: String,
        limit: Int
    ): List<SearchRow> {
        val scoped = source != null && cid != null
        val sql = "SELECT m.source, m.cid, m.seq, m.id, m.role, m.text, m.thought, m.raw " +
            "FROM $FTS_TABLE JOIN messages m ON m.rowid=$FTS_TABLE.rowid WHERE " +
            (if (scoped) "m.source=? AND m.cid=? AND " else "") +
            "$FTS_TABLE MATCH ? ORDER BY m.seq DESC, m.rowid DESC LIMIT ?"
        val args = mutableListOf<String>()
        if (scoped) {
            args += source!!.wire
            args += cid!!
        }
        args += match
        args += limit.toString()
        return db.rawQuery(sql, args.toTypedArray()).use { cursor -> readSearchRows(cursor) }
    }

    private fun queryLike(
        db: SQLiteDatabase,
        source: Source?,
        cid: String?,
        query: String,
        limit: Int
    ): List<SearchRow> {
        val scoped = source != null && cid != null
        val pattern = likePattern(query)
        val sql = "SELECT source, cid, seq, id, role, text, thought, raw FROM messages WHERE " +
            (if (scoped) "source=? AND cid=? AND " else "") +
            "(text LIKE ? ESCAPE '$LIKE_ESCAPE' OR thought LIKE ? ESCAPE '$LIKE_ESCAPE') " +
            "ORDER BY seq DESC, rowid DESC LIMIT ?"
        val args = mutableListOf<String>()
        if (scoped) {
            args += source!!.wire
            args += cid!!
        }
        args += pattern
        args += pattern
        args += limit.toString()
        return db.rawQuery(sql, args.toTypedArray()).use { cursor -> readSearchRows(cursor) }
    }

    private fun readSearchRows(cursor: Cursor): List<SearchRow> {
        val out = mutableListOf<SearchRow>()
        while (cursor.moveToNext()) {
            out += SearchRow(
                sourceWire = cursor.getString(0) ?: "",
                cid = cursor.getString(1) ?: "",
                seq = cursor.getLong(2),
                messageId = cursor.getString(3) ?: "",
                role = cursor.getString(4) ?: "",
                text = cursor.getString(5) ?: "",
                thought = cursor.getString(6) ?: "",
                raw = cursor.getString(7) ?: ""
            )
        }
        return out
    }

    /**
     * `%` `_` and the escape character are literals in a user query, so a
     * search for "100%" finds that string instead of everything.
     */
    private fun likePattern(query: String): String = buildString {
        append('%')
        for (ch in query) {
            if (ch == LIKE_ESCAPE || ch == '%' || ch == '_') append(LIKE_ESCAPE)
            append(ch)
        }
        append('%')
    }

    /**
     * The query re-expressed as one FTS4 phrase: FTS operators are syntax,
     * so everything that is not a letter or digit collapses to a space
     * (the `"` quoting also means no operator can survive). Null when
     * nothing indexable is left, and the caller goes straight to LIKE.
     */
    private fun ftsMatchExpression(query: String): String? {
        val cleaned = buildString {
            var pendingSpace = false
            for (ch in query) {
                if (ch.isLetterOrDigit()) {
                    if (pendingSpace && isNotEmpty()) append(' ')
                    pendingSpace = false
                    append(ch)
                } else {
                    pendingSpace = true
                }
            }
        }
        if (cleaned.isEmpty()) return null
        return "\"$cleaned\""
    }

    /** Cached-message search over text and thought, newest first. */
    suspend fun searchMessages(query: String): List<Message> {
        if (query.isBlank()) return emptyList()
        return read { db ->
            searchRows(db, null, null, query, 50).mapNotNull { row ->
                runCatching { BridgeJson.decodeFromString<Message>(row.raw) }.getOrNull()
            }
        }
    }

    /** The on-disk footprint (db + WAL sidecars); an emptied cache reads 0. */
    suspend fun sizeBytes(): Long = withContext(Dispatchers.IO) {
        cacheSizeForDisplay(rawSizeBytes(), helper.readableDatabase)
    }

    /** Synchronous-size fast path for the settings row on first paint. */
    fun sizeBytesNow(): Long {
        val db = runCatching { helper.readableDatabase }.getOrNull() ?: return rawSizeBytes()
        return cacheSizeForDisplay(rawSizeBytes(), db)
    }

    private fun rawSizeBytes(): Long {
        var total = 0L
        for (suffix in listOf("", "-wal", "-shm")) {
            val file = File(dbPath + suffix)
            if (file.exists()) total += file.length()
        }
        return total
    }

    /**
     * An emptied cache is exactly 0 B on the settings row: after
     * `clear()` the schema pages still occupy ~20–32 KB of file, which is
     * not user data, so a cache holding no rows at all displays as empty.
     */
    private fun cacheSizeForDisplay(rawBytes: Long, db: SQLiteDatabase): Long {
        if (rawBytes <= 0L) return 0L
        val counts = runCatching {
            intArrayOf(
                tableCount(db, "sessions"),
                tableCount(db, "messages"),
                android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM kv_meta WHERE key<>?", arrayOf(OWNER_KEY)).toInt()
            )
        }.getOrNull() ?: return rawBytes
        return displayCacheSize(rawBytes, counts[0], counts[1], counts[2])
    }

    private fun tableCount(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    /**
     * Empties every table (settings' one-tap clear) and reports what
     * actually happened (audit A11): [CacheClearResult.Failure] when the
     * durable wipe itself failed, PartialFailure when the rows are gone
     * but a secondary step (FTS rebuild, VACUUM) failed, Success when
     * everything landed. CancellationException always propagates.
     */
    suspend fun clear(): CacheClearResult = clearData(true)

    suspend fun wipeIdentity(): CacheClearResult = clearData(false)

    private suspend fun clearData(keepOwner: Boolean): CacheClearResult = withContext(Dispatchers.IO) {
        // Invalidate every write fence captured before the clear (A04):
        // writes queued by the pre-clear world must not land afterwards
        // and resurrect the rows being wiped.
        bumpWriteEpoch()
        val db: SQLiteDatabase
        try {
            db = helper.writableDatabase
            db.beginTransaction()
            try {
                // The owner identity is not cache content: snapshot it
                // before the wipe and restore it in the same transaction,
                // so a cleared cache does not masquerade as a legacy
                // orphaned one on the next read (A11).
                var owner: String? = null
                db.query(
                    "kv_meta", arrayOf("value"), "key=?",
                    arrayOf(OWNER_KEY), null, null, null, "1"
                ).use { cursor ->
                    if (cursor.moveToFirst()) owner = cursor.getString(0)
                }
                db.delete("messages", null, null)
                db.delete("sessions", null, null)
                db.delete("kv_meta", null, null)
                // Phase 11: recorded timelines go with the rows they describe,
                // so a cleared cache really is empty (and reads as 0 B).
                db.delete("sync_cursors", null, null)
                if (keepOwner && owner != null) {
                    db.insertOrThrow(
                        "kv_meta", null, ContentValues().apply {
                            put("key", OWNER_KEY)
                            put("value", owner)
                        }
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext CacheClearResult.Failure
        }
        val ftsOk = rebuildFts(db)
        val vacuumOk = runCatching { db.execSQL("VACUUM") }.isSuccess
        if (ftsOk && vacuumOk) CacheClearResult.Success else CacheClearResult.PartialFailure
    }

    /**
     * One-shot removal of everything the retired CLI source cached on this
     * device (desktop-only build). Runs in a single transaction so a crash
     * mid-purge can never leave sessions without their messages.
     *
     * `desktop` rows are untouched: every DELETE is scoped to
     * `source = 'cli'`, and the kv_meta sweep compares keys in Kotlin
     * instead of in SQL (see below).
     *
     * Returns the number of message rows removed; 0 means there was
     * nothing to do and the FTS index is left alone.
     *
     * Called once, asynchronously, after [AppPrefs.purgedLegacyCli] has
     * already been persisted at boot. If the process dies before this runs,
     * the marker is set and the purge is NOT retried: the leftovers stay in
     * the file but are unreachable (every read filters `desktop`, and
     * Source.fromWire("cli") is null), so this is a few KB, not a bug.
     *
     * Why the kv_meta sweep does not use LIKE: [syncCursorKey] embeds
     * `\u0000` separators, and SQLite's LIKE truncates BOTH its pattern and
     * its haystack at the first NUL (`char(0)` evaluates to an empty
     * string, and length()/quote() do the same). Measured on sqlite
     * 3.50.6: `key LIKE 'sync_cursor'||char(0)||'cli'||char(0)||'%'`
     * matched the *desktop* cursor row too — it would have silently
     * deleted real desktop sync state. Reading the keys out and comparing
     * the prefix in Kotlin keeps the NUL bytes intact and deletes by exact
     * key, so only `sync_cursor\0cli\0…` rows can ever match.
     */
    suspend fun purgeLegacyCli(): Int = withContext(Dispatchers.IO) {
        val db = helper.writableDatabase
        var deletedMessages = 0
        db.beginTransaction()
        try {
            deletedMessages = db.delete("messages", "source=?", arrayOf(LEGACY_CLI_SOURCE))
            db.delete("sessions", "source=?", arrayOf(LEGACY_CLI_SOURCE))
            // A v2 database has no sync_cursors table at all; nothing to do.
            runCatching { db.delete("sync_cursors", "source=?", arrayOf(LEGACY_CLI_SOURCE)) }
            purgeLegacyCliCursors(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // Stale FTS entries would otherwise keep surfacing in global search
        // as hits whose conversation no longer exists.
        if (deletedMessages > 0) rebuildFts(db)
        deletedMessages
    }

    /** Deletes the `sync_cursor\0cli\0…` kv_meta rows, matched byte-exactly. */
    private fun purgeLegacyCliCursors(db: SQLiteDatabase) {
        val all = mutableListOf<String>()
        runCatching {
            db.rawQuery("SELECT key FROM kv_meta", null).use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let { all += it }
            }
        }
        for (key in legacyCliCursorKeys(all.asSequence())) {
            db.delete("kv_meta", "key=?", arrayOf(key))
        }
    }

    /**
     * Re-aligns the FTS4 index with the content table after a write: the
     * external-content `rebuild` command re-reads `messages` and keys each
     * document by its content-table rowid, which is the docid. Skipped for
     * good once a rebuild has failed, so a build without the module costs
     * one failed statement, not one per save.
     */
    /**
     * @return false only when a rebuild was attempted and failed (the
     * index is then disabled for good and search uses the LIKE fallback,
     * so callers surface it as a partial degradation, audit A11). The
     * known-unavailable skip counts as success: it is the designed path.
     */
    private fun rebuildFts(db: SQLiteDatabase): Boolean {
        if (!ftsAvailable) return true
        return runCatching { db.execSQL(FTS_REBUILD_SQL); true }
            .onFailure { ftsAvailable = false }
            .getOrDefault(false)
    }

    /**
     * Drops least-recently-accessed conversations until the LOGICAL
     * database size is back under the cap (audit A08): victims are
     * estimated in one pass, deleted in a single transaction, and the
     * file is reclaimed once at the end. The loop must run on logical
     * size (live pages from the page_count/freelist_count pragmas),
     * never the physical file size: deleted pages sit on the freelist
     * until the reclaim pass, so a physical-size loop would evict
     * every conversation before noticing. Between rounds the pragma
     * figure is recomputed; each round evicts at least one session,
     * so the loop terminates.
     */
    private fun evictIfNeeded(db: SQLiteDatabase, owner: String?, epoch: Long) {
        if (!writeAllowed(owner, epoch)) return
        var logical = logicalDbBytes(db)
        if (logical <= LOCAL_CACHE_BYTES) return
        var evictedAny = false
        while (true) {
            // Estimate phase (no writes): walk LRU order, subtracting
            // each victim's stored footprint until projected under cap.
            val victims = mutableListOf<Pair<String, String>>()
            var projected = logical
            db.query(
                "sessions", arrayOf("source", "cid"), null, null, null, null,
                "accessed_ms ASC"
            ).use { cursor ->
                while (cursor.moveToNext() && projected > LOCAL_CACHE_BYTES) {
                    val src = cursor.getString(0) ?: continue
                    val cid = cursor.getString(1) ?: continue
                    if (src.isEmpty() || cid.isEmpty()) continue
                    if (victims.any { it.first == src && it.second == cid }) continue
                    projected -= victimFootprint(db, src, cid)
                    victims += src to cid
                }
            }
            if (victims.isEmpty()) break
            db.beginTransaction()
            try {
                if (!writeAllowed(owner, epoch)) return
                for ((src, cid) in victims) {
                    db.delete("messages", "source=? AND cid=?", arrayOf(src, cid))
                    db.delete("sessions", "source=? AND cid=?", arrayOf(src, cid))
                    db.delete("sync_cursors", "source=? AND cid=?", arrayOf(src, cid))
                    // The cursor's kv_meta twin goes with its rows (audit
                    // A07): exact-key delete, same transaction — a survivor
                    // cursor would reopen this conversation against a
                    // baseline its messages no longer exist to cover.
                    db.delete("kv_meta", "key=?", arrayOf(syncCursorKey(src, cid)))
                }
                db.setTransactionSuccessful()
                evictedAny = true
            } finally {
                db.endTransaction()
            }
            logical = logicalDbBytes(db)
            if (logical <= LOCAL_CACHE_BYTES) break
        }
        if (evictedAny) {
            // One index rebuild for the whole batch (never per victim):
            // deleted docs must leave the index before rowids can be
            // reused by later inserts.
            rebuildFts(db)
            runCatching { db.execSQL("VACUUM") }
        }
    }

    /** Stored bytes of one conversation (text+thought+raw, the columns
     * that dominate its footprint) plus a per-row overhead fudge. */
    private fun victimFootprint(db: SQLiteDatabase, source: String, cid: String): Long {
        var total = 256L
        db.rawQuery(
            "SELECT COALESCE(SUM(length(CAST(text AS BLOB)) + length(CAST(thought AS BLOB)) + length(CAST(raw AS BLOB))), 0) " +
                "FROM messages WHERE source=? AND cid=?",
            arrayOf(source, cid)
        ).use { cursor ->
            if (cursor.moveToFirst()) total += cursor.getLong(0)
        }
        return total
    }

    /** Logical database size in bytes: live pages only, from the
     * page_count / freelist_count / page_size pragmas. */
    private fun logicalDbBytes(db: SQLiteDatabase): Long {
        fun pragmaLong(name: String): Long =
            db.rawQuery("PRAGMA $name", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            }
        val pageSize = pragmaLong("page_size").takeIf { it > 0 } ?: 4096L
        val livePages = (pragmaLong("page_count") - pragmaLong("freelist_count")).coerceAtLeast(0L)
        return livePages * pageSize
    }

    private fun roleWire(role: Role): String = when (role) {
        Role.User -> "user"
        Role.Assistant -> "assistant"
        Role.Thought -> "thought"
        Role.Tool -> "tool"
        Role.System -> "system"
    }

    private class CacheDb(
        context: Context,
        /** Called when this build of SQLite cannot provide the FTS4 index. */
        private val onFtsUnavailable: () -> Unit
    ) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            // WAL + NORMAL sync: the writer sees the db without blocking reads.
            db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
            db.execSQL("PRAGMA synchronous=NORMAL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(SESSIONS_TABLE_FULL_SQL)
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS messages (
                    source TEXT NOT NULL, cid TEXT NOT NULL, seq INTEGER NOT NULL,
                    id TEXT, role TEXT, text TEXT, thought TEXT, raw TEXT,
                    PRIMARY KEY(source, cid, seq))"""
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS kv_meta (key TEXT PRIMARY KEY, value TEXT)")
            // v3: the Seq numbering each conversation's cached rows came
            // from. A fresh install gets the column up front; an upgrade
            // from v2 adds it idempotently in onUpgrade below.
            db.execSQL(TIMELINE_TABLE_FULL_SQL)
            // A build without FTS4 still caches; search falls back to LIKE
            // for the life of the instance instead of retrying every write.
            createSearchSchema(db, backfill = false)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // v1's FTS5 virtual table never existed on a device whose
                // SQLite lacks the module; dropping it is a no-op there and
                // removes the dead entry where FTS5 does exist.
                runCatching { db.execSQL("DROP TABLE IF EXISTS $LEGACY_FTS_TABLE") }
                // Existing rows predate the index (they were cached while
                // every FTS statement failed), so backfill once here.
                createSearchSchema(db, backfill = true)
            }
            if (oldVersion < 3) migrateTimelineVersion(db)
            if (oldVersion < 4) migrateSessionMeta(db)
        }

        /**
         * v3 -> v4 (v1.5.0, F5b): the cached session row learns the phone's
         * pin / alias / archive flag.
         *
         * The full table is created first and only when it is missing, then
         * the ALTERs are chosen from PRAGMA, so a retried upgrade is a no-op
         * and a database whose sessions table never made it gets the v4
         * shape instead of a "no such table" error. Nothing is dropped or
         * rewritten: every cached session and message survives, with the
         * three new columns at their defaults (not pinned, no alias, not
         * archived).
         */
        private fun migrateSessionMeta(db: SQLiteDatabase) {
            runCatching { db.execSQL(SESSIONS_TABLE_FULL_SQL) }
            val columns = runCatching { tableColumns(db, "sessions") }.getOrDefault(emptySet())
            for (sql in sessionMetaAlterSqls(columns)) runCatching { db.execSQL(sql) }
            // Read the schema back: an ALTER that silently failed (read-only
            // file, damaged page) must not be recorded as done — the version
            // bump happens outside this function, and a "v4" database whose
            // columns are missing would fail every later write. The session
            // list is only a cache, so rebuilding it is the bounded repair;
            // cached messages are never touched.
            val after = runCatching { tableColumns(db, "sessions") }.getOrDefault(emptySet())
            if (after.isNotEmpty() && !after.containsAll(sessionMetaColumns())) {
                runCatching { db.execSQL("DROP TABLE IF EXISTS sessions") }
                runCatching { db.execSQL(SESSIONS_TABLE_FULL_SQL) }
            }
        }

        /**
         * v2 -> v3 (phase 11): per-conversation timeline_version.
         *
         * Order matters and both steps are re-runnable. The table is created
         * first because a v2 database never had a `sync_cursors` table at
         * all — its coverage cursor lives in `kv_meta` — so the ALTER would
         * fail outright on a real upgrade. Then the column is added only
         * when PRAGMA says it is missing, which is what makes a re-run of
         * this migration (an interrupted upgrade that the platform retries,
         * a hand-repaired database) a no-op instead of an error.
         *
         * Nothing in the old schema is dropped, renamed or rewritten: every
         * v2 setting, session, message and coverage cursor survives exactly
         * as it was, and each existing conversation simply has no recorded
         * version yet (absent row), which the controller treats as "never
         * verified against any numbering" and repairs with one silent
         * rebuild the first time a v1.3.1 host answers.
         */
        private fun migrateTimelineVersion(db: SQLiteDatabase) {
            runCatching { db.execSQL(TIMELINE_TABLE_SQL) }
            val columns = runCatching { tableColumns(db, "sync_cursors") }.getOrDefault(emptySet())
            timelineVersionAlterSql(columns)?.let { sql -> runCatching { db.execSQL(sql) } }
        }

        /** The column names a table actually has; empty when it is absent. */
        private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
            val out = LinkedHashSet<String>()
            runCatching {
                db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                    val nameIndex = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIndex >= 0) cursor.getString(nameIndex)?.let { out += it }
                    }
                }
            }
            return out
        }

        /**
         * Idempotent: the search index and the optional FTS4 table, then a
         * one-shot backfill so rows cached before the upgrade are
         * searchable through the phrase channel too.
         */
        private fun createSearchSchema(db: SQLiteDatabase, backfill: Boolean) {
            runCatching { db.execSQL(MESSAGES_SEARCH_INDEX_SQL) }
            runCatching {
                db.execSQL(FTS_CREATE_SQL)
                if (backfill) db.execSQL(FTS_REBUILD_SQL)
            }.onFailure { onFtsUnavailable() }
        }

        private companion object {
            const val DB_NAME = "agy-local-cache.db"
            // v2: FTS4 full-text index + (source, cid, seq) search index.
            // v3: sync_cursors.timeline_version (phase 11, v1.3.1).
            // v4: sessions.pinned / custom_title / archived (v1.5.0, F5b).
            const val DB_VERSION = 4
        }
    }
}
