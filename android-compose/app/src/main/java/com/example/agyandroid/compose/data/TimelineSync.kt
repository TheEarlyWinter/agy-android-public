package com.example.agyandroid.compose.data

/**
 * Phase 11 (v1.3.1): what one received timeline_version means for the
 * cache we already hold.
 *
 * The cache stores the numbering system its rows came from, per
 * (source, cid). A host that switches numbering (v1.3.0's ACP / fallback
 * Seq to v1.3.1's transcript Seq) renumbers the SAME conversation, so
 * merging those rows by seq silently duplicates some messages and drops
 * others. The only safe repair is a whole-conversation rebuild.
 *
 * Rules, and why each one exists:
 *  - [TimelineAction.None] when the host sent no version at all
 *    (`incoming <= 0`): a pre-v1.3.1 bridge, or the session/load fallback
 *    for a session with no transcript file. "Unknown" must never be read
 *    as "different", or every such host would rebuild on every frame.
 *  - [TimelineAction.Rebuild] when nothing is stored yet (`stored == null`)
 *    and the host names a version: the cache was written by a build that
 *    never recorded a version (the v1.3.0 -> v1.3.1 upgrade), so its rows
 *    cannot be proven to belong to the numbering now on the wire.
 *  - [TimelineAction.Rebuild] when the versions differ outright.
 *  - [TimelineAction.None] when they match: plain incremental sync.
 */
enum class TimelineAction { None, Rebuild }

/**
 * The decision above, pure so a JVM test can pin every branch.
 *
 * [stored] is null when this conversation has never recorded a version —
 * distinct from a recorded 0, which can only come from a host that
 * actually answered `timeline_version: 0`.
 */
fun timelineVersionAction(incoming: Int, stored: Int?): TimelineAction = when {
    incoming <= 0 -> TimelineAction.None
    stored == null -> TimelineAction.Rebuild
    stored == incoming -> TimelineAction.None
    else -> TimelineAction.Rebuild
}

/**
 * Rate limit for silent timeline rebuilds, per conversation.
 *
 * A rebuild is a whole-conversation refetch, so it must never become a
 * request loop: a host that flaps between two versions (a session gaining
 * and losing its transcript file, so one poll answers 2 and the next 0/1)
 * would otherwise rebuild forever in the background. The guard allows the
 * first attempt immediately, then backs off geometrically between
 * attempts, and finally parks the conversation for a long cooldown after
 * [maxAttempts]. Success clears everything, so an ordinary upgrade costs
 * exactly one rebuild.
 *
 * Not thread-safe by design: the controller only touches it under its
 * identity lock, the same one every frame application runs under.
 */
class TimelineRebuildGuard(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val baseDelayMs: Long = 2_000,
    private val maxDelayMs: Long = 60_000,
    private val maxAttempts: Int = 3,
    private val cooldownMs: Long = 10 * 60_000
) {
    private class Slot(var attempts: Int = 0, var notBefore: Long = 0, var cooldownUntil: Long = 0)

    private val slots = HashMap<ConvKey, Slot>()

    /** May this conversation start a rebuild right now? */
    fun allows(key: ConvKey): Boolean {
        val slot = slots[key] ?: return true
        val now = nowMs()
        if (slot.cooldownUntil > now) return false
        if (slot.notBefore > now) return false
        if (slot.cooldownUntil != 0L && slot.cooldownUntil <= now) {
            // The cooldown expired: give the conversation one fresh attempt
            // instead of treating the old attempt count as still standing.
            slot.attempts = 0
            slot.cooldownUntil = 0
        }
        return true
    }

    /** Records the start of an attempt, before its outcome is known. */
    fun onStarted(key: ConvKey) {
        val slot = slots.getOrPut(key) { Slot() }
        slot.attempts += 1
        if (slot.attempts >= maxAttempts) {
            slot.cooldownUntil = nowMs() + cooldownMs
            slot.notBefore = 0
        } else {
            val delay = backoffDelay(slot.attempts, baseDelayMs, maxDelayMs)
            slot.notBefore = nowMs() + delay
        }
    }

    /**
     * The rebuild landed: the cache now belongs to the new numbering, so
     * this conversation is back to a clean slate. A rebuild that FAILS
     * needs no separate bookkeeping — [onStarted] already scheduled the
     * backoff, and the version was never recorded, so the next sync past
     * the backoff window tries again by itself.
     */
    fun onSuccess(key: ConvKey) {
        slots.remove(key)
    }

    /** Forget every conversation (identity switch / cache wipe). */
    fun reset() {
        slots.clear()
    }
}

/** 2s, 4s, 8s, ... capped — the wait after the n-th attempt failed. */
fun backoffDelay(attempt: Int, baseDelayMs: Long, maxDelayMs: Long): Long {
    if (attempt <= 0) return 0
    val shift = (attempt - 1).coerceAtMost(16)
    val scaled = baseDelayMs shl shift
    return if (scaled <= 0 || scaled > maxDelayMs) maxDelayMs else scaled
}

/**
 * What [AppController.onHistorySyncFrame] must do once a frame's rows are
 * merged into the store and persisted. Pure and exhaustive so the
 * truncated / gap / tiling / in-place-only cases are decided in one place
 * instead of an if-chain nobody can test.
 */
enum class HistorySyncAction {
    /** Nothing arrived that the boundary has to account for. */
    Nothing,

    /** The rows tile from the boundary to the host total: advance the cursor. */
    CommitCursor,

    /** The frame skipped or truncated something: pull the interval. */
    FillIncremental,

    /** The host renumbered the timeline: replace the whole conversation. */
    QuietRebuild
}

/**
 * The history_sync policy, pure.
 *
 * [inPlaceOnly] is the phase-11 case that used to be mishandled: a frame
 * whose every row already sits at or below the verified boundary carries
 * no new seq at all — a tool that just turned green, a settled tail
 * paragraph — so it must never be read as a gap and never cause a second
 * fetch. Those frames still merge in place (the store upserts by seq) and
 * are still persisted; they simply change no coverage arithmetic.
 *
 * [rebuildAllowed] is the backoff gate from [TimelineRebuildGuard]: the
 * renumbering decision wins over everything else, and when the gate says
 * no we do nothing at all rather than merge rows from the other numbering
 * into this cache.
 */
fun planHistorySync(
    totalSeq: Long,
    minSeq: Long?,
    maxSeq: Long?,
    truncated: Boolean,
    boundary: Long,
    incomingTimelineVersion: Int,
    storedTimelineVersion: Int?,
    rebuildAllowed: Boolean,
    staleBaseline: Boolean = false
): HistorySyncAction {
    // A stale baseline is the host saying, in so many words, "the timeline you
    // hold no longer exists". It outranks every arithmetic below, including
    // [inPlaceOnly]: a rewritten file whose three rows all sit at or under our
    // boundary is exactly the case that used to merge rows 1..3 into a cache
    // still holding rows 4..100 from the file that was replaced.
    if (staleBaseline) {
        return if (rebuildAllowed) HistorySyncAction.QuietRebuild else HistorySyncAction.Nothing
    }
    // Nothing cached (boundary 0) means nothing to repair: a brand-new
    // conversation's first sync is numbered by whatever the host says, and
    // rebuilding it would just be the same fetch twice.
    val renumbered = boundary > 0 &&
        timelineVersionAction(incomingTimelineVersion, storedTimelineVersion) == TimelineAction.Rebuild
    if (renumbered) {
        return if (rebuildAllowed) HistorySyncAction.QuietRebuild else HistorySyncAction.Nothing
    }
    // The host fell back to a replay (version 0) for a conversation we know
    // was transcript-numbered, and the timeline it reports is SHORTER than the
    // one we hold: no increment can explain that, so it is a different
    // numbering. One guarded rebuild reconciles it; [rebuildAllowed] is the
    // retry cap that stops a flapping host from looping.
    val versionLost = boundary > 0 && incomingTimelineVersion <= 0 && (storedTimelineVersion ?: 0) > 0
    if (versionLost && totalSeq < boundary) {
        return if (rebuildAllowed) HistorySyncAction.QuietRebuild else HistorySyncAction.Nothing
    }
    val hasRows = minSeq != null && maxSeq != null
    val inPlaceOnly = hasRows && maxSeq <= boundary && totalSeq <= boundary
    if (inPlaceOnly) return HistorySyncAction.Nothing
    if (truncated) return HistorySyncAction.FillIncremental
    val gapSuspected = totalSeq > boundary && (!hasRows || minSeq > boundary + 1)
    if (gapSuspected) return HistorySyncAction.FillIncremental
    val tiles = hasRows && totalSeq > boundary && maxSeq == totalSeq && minSeq <= boundary + 1
    if (tiles) return HistorySyncAction.CommitCursor
    // A frame that neither tiles nor is purely in place, while the host
    // reports content past our boundary: fill the hole from the boundary
    // rather than let the cursor sit behind forever.
    if (totalSeq > boundary) return HistorySyncAction.FillIncremental
    return HistorySyncAction.Nothing
}

/**
 * True when an incoming `history_sync` frame belongs to a different or reset
 * timeline and MUST NOT be merged into the in-memory store or local SQLite
 * cache before a whole-conversation replacement lands — even when the rebuild
 * backoff gate temporarily defers that replacement.
 */
fun historySyncIncompatibleWithCache(
    totalSeq: Long,
    boundary: Long,
    incomingTimelineVersion: Int,
    storedTimelineVersion: Int?,
    staleBaseline: Boolean
): Boolean {
    if (staleBaseline) return true
    if (boundary > 0 &&
        timelineVersionAction(incomingTimelineVersion, storedTimelineVersion) == TimelineAction.Rebuild
    ) {
        return true
    }
    val versionLost = boundary > 0 && incomingTimelineVersion <= 0 && (storedTimelineVersion ?: 0) > 0
    return versionLost && totalSeq < boundary
}

/**
 * True when a normal `/history` tail fetch returned a numbering incompatible
 * with this conversation's existing cached cursor (for example the first open
 * after upgrading v1.3.0 -> v1.3.1 where `storedTimelineVersion` is still null
 * and `pageTotalSeq == existingCursor`). Promoting that tail fetch directly to
 * an atomic whole-conversation replace avoids mixing two numbering schemes and
 * avoids a redundant second round-trip.
 */
fun tailPageRequiresTimelineRebuild(
    existingCursor: Long?,
    pageTotalSeq: Long?,
    incomingTimelineVersion: Int,
    storedTimelineVersion: Int?
): Boolean {
    val boundary = existingCursor ?: return false
    if (boundary <= 0L || pageTotalSeq == null) return false
    if (timelineVersionAction(incomingTimelineVersion, storedTimelineVersion) == TimelineAction.Rebuild) {
        return true
    }
    val versionLost = incomingTimelineVersion <= 0 && (storedTimelineVersion ?: 0) > 0
    return versionLost && pageTotalSeq < boundary
}

/**
 * The v3 migration statement for the per-conversation timeline column, or
 * null when the column is already there. Split out of the SQLite helper so
 * a plain JVM test can prove the migration is idempotent without an
 * Android SQLite build: the same ALTER must never run twice, and it must
 * carry a NOT NULL default so every pre-existing row stays readable.
 */
fun timelineVersionAlterSql(existingColumns: Set<String>): String? =
    if (existingColumns.contains("timeline_version")) null else TIMELINE_ALTER_SQL

const val TIMELINE_ALTER_SQL: String =
    "ALTER TABLE sync_cursors ADD COLUMN timeline_version INTEGER NOT NULL DEFAULT 0"

/** v3 table for hosts upgraded from a database that never had it. */
const val TIMELINE_TABLE_SQL: String =
    "CREATE TABLE IF NOT EXISTS sync_cursors (source TEXT NOT NULL, cid TEXT NOT NULL, " +
        "PRIMARY KEY(source, cid))"

/** A fresh (v3) install creates the table with the column in one go. */
const val TIMELINE_TABLE_FULL_SQL: String =
    "CREATE TABLE IF NOT EXISTS sync_cursors (source TEXT NOT NULL, cid TEXT NOT NULL, " +
        "timeline_version INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(source, cid))"
