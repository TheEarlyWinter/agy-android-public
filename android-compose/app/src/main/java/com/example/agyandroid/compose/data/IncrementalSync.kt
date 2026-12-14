package com.example.agyandroid.compose.data

/**
 * The result of one locked-interval incremental fetch (A03).
 *
 * [complete] is true only when the fetched pages provably cover the whole
 * interval (oldBoundary, [lockedUpper]]: the tail page plus every backfill
 * page down to the boundary. Only then may the caller advance its stored
 * coverage cursor to [lockedUpper]. [staleBaseline] means the host
 * timeline restarted below the caller's boundary (seq reset on replay):
 * the caller must re-baseline from a fresh tail instead of merging.
 */
/** What an ordinary newest-80 tail page may do to the stored cursor. */
enum class TailCursorAction { Advance, KeepAndFill, Rebuild }

/**
 * Tail-page cursor policy (A03 round 3), pure:
 * - an explicit empty page against a positive existing cursor is a
 *   confirmed reset -> [TailCursorAction.Rebuild];
 * - with an existing cursor behind the page total, the tail may display
 *   and feed the fill, but must NOT jump the cursor over the uncovered
 *   interval -> [TailCursorAction.KeepAndFill];
 * - otherwise (no cursor yet, or nothing newer) advancing is honest.
 */
fun tailCursorAction(existingCursor: Long?, pageTotalSeq: Long?, pageMessageCount: Int): TailCursorAction =
    when {
        // Confirmed empty (explicit 0, no messages) against history we hold.
        pageTotalSeq == 0L && pageMessageCount == 0 && (existingCursor ?: 0L) > 0L ->
            TailCursorAction.Rebuild
        // Unknown total (field absent): the tail may display/feed the
        // fill, but must never write a cursor guessed from nothing.
        pageTotalSeq == null -> TailCursorAction.KeepAndFill
        existingCursor != null && pageTotalSeq in 1 until existingCursor -> TailCursorAction.Rebuild
        existingCursor != null && pageTotalSeq > existingCursor ->
            TailCursorAction.KeepAndFill
        else -> TailCursorAction.Advance
    }

/**
 * Fresh-baseline commit fallback (v1.2.0, bug 1), pure.
 *
 * The very first tail fetch of a conversation commits its rows AND the
 * cursor with a compare-and-swap on "no cursor yet". A concurrent writer
 * (a live `history_sync`, a reconnect sync, or a second load in the same
 * frame) can land a cursor between our read and that CAS, and the CAS
 * then fails through no fault of the page we are holding. Discarding that
 * page and showing "保存历史失败，请重试" was the bug.
 *
 * Returns the cursor to fill from — i.e. the rows still land, via
 * KeepAndFill — or null when the failure is genuine and must surface:
 *  - [casCommitted]: nothing to degrade;
 *  - a rebuild conflict, or an existing cursor we already had: the strict
 *    rules still own the outcome;
 *  - no cursor was written by anyone: the write really was rejected
 *    (identity fence / epoch), so the caller must keep reporting it.
 */
fun tailCasFallbackCursor(
    rebuild: Boolean,
    existingCursor: Long?,
    casCommitted: Boolean,
    cursorAfterFailure: Long?
): Long? = when {
    casCommitted -> null
    rebuild -> null
    existingCursor != null -> null
    cursorAfterFailure == null -> null
    else -> cursorAfterFailure
}

data class IncrementalResult(
    val messages: List<Message> = emptyList(),
    val lockedUpper: Long = 0,
    val complete: Boolean = false,
    val staleBaseline: Boolean = false,
    /** The running flag of the most recent page actually fetched, if the bridge sent one. */
    val running: Boolean? = null,
    val config: SessionConfig? = null,
    /** False when the bridge never sent total_seq: coverage is unknown, cursor must not move. */
    val totalKnown: Boolean = true,
    /**
     * Phase 11: the Seq numbering the pages were read with, as the host
     * reported it (0 when the field was absent or the host fell back to
     * session/load). The caller compares it with the version on record
     * BEFORE merging, so a renumbered timeline never gets merged in.
     */
    val timelineVersion: Int = 0
)

/**
 * Fetches every message after [oldBoundary] up to the total the first
 * response reports, without ever jumping a middle gap.
 *
 * The bridge's `since_seq` page keeps the NEWEST `limit` messages after
 * the cursor, so a burst larger than one page arrives as a tail slice
 * with a hole between the boundary and the slice. This walks backwards
 * with `before_seq = smallest seq fetched so far` until the pages tile
 * down to the boundary (a short page — fewer than `limit` rows — proves
 * nothing older remains above the boundary; seq arithmetic gaps from
 * dropped empty chunks are phantom numbers, not missing messages).
 * Pages are bounded by [maxPages]; an empty, duplicate or non-progressing
 * page ends the walk as incomplete instead of looping. Real-time rows
 * landing during the walk are the caller's merge problem (dedup by seq
 * there) — coverage here is judged from HTTP pages only, and the upper
 * bound is locked from the first page, so a racing live row can never
 * push the cursor over an unfetched gap.
 */
suspend fun fetchIncrementalInterval(
    oldBoundary: Long,
    limit: Int = 80,
    maxPages: Int = 40,
    fetch: suspend (sinceSeq: Long, beforeSeq: Long) -> HistoryResponse
): IncrementalResult {
    val pageLimit = if (limit > 0) limit else 80
    val bySeq = LinkedHashMap<Long, Message>()
    var running: Boolean? = null
    var config: SessionConfig? = null
    // Phase 11: the highest timeline_version any page reported for this
    // walk. A page that omits the field contributes 0, which never
    // outvotes a real version.
    var timelineVersion = 0

    fun addPage(page: HistoryResponse) {
        page.running?.let { running = it }
        page.config?.let { config = it }
        if (page.timelineVersion > timelineVersion) timelineVersion = page.timelineVersion
        for (msg in page.messages) {
            if (msg.seq > oldBoundary && msg.seq !in bySeq) bySeq[msg.seq] = msg
        }
    }

    val first = try {
        fetch(oldBoundary, 0L)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        return IncrementalResult(lockedUpper = oldBoundary, complete = false)
    }
    val lockedUpper = first.totalSeq
    // Unknown total (A03 round 4): an older bridge omitted the field.
    // Collect what the page carries for display, but never claim
    // coverage, never declare a reset, never move the cursor.
    if (lockedUpper == null) {
        addPage(first)
        return IncrementalResult(
            messages = bySeq.values.sortedBy { it.seq },
            lockedUpper = oldBoundary, complete = false, totalKnown = false,
            running = running, config = config, timelineVersion = timelineVersion
        )
    }
    // Host-confirmed EMPTY history (A03 round 3): total 0 with no
    // messages and a positive boundary we already hold history for is a
    // reset to empty, NOT "nothing new" — guarding the old cursor would
    // resurrect the dead timeline. (An old bridge that omits total_seq
    // on a non-empty page still carries messages, so it cannot land here.)
    if (lockedUpper == 0L && first.messages.isEmpty() && oldBoundary > 0) {
        return IncrementalResult(
            lockedUpper = 0L, staleBaseline = true,
            running = first.running, config = first.config,
            timelineVersion = first.timelineVersion
        )
    }
    if (lockedUpper in 1 until oldBoundary) {
        return IncrementalResult(
            lockedUpper = lockedUpper, staleBaseline = true,
            running = first.running, config = first.config,
            timelineVersion = first.timelineVersion
        )
    }
    addPage(first)

    // Nothing newer on the host (or nothing at all): vacuously covered.
    if (lockedUpper <= oldBoundary) {
        return IncrementalResult(
            messages = bySeq.values.toList(), lockedUpper = lockedUpper.coerceAtLeast(oldBoundary),
            complete = true, running = running, config = config, timelineVersion = timelineVersion
        )
    }

    var coveredBelow = bySeq.isEmpty() && first.messages.isEmpty() ||
        bySeq.keys.minOrNull()?.let { it <= oldBoundary + 1 } == true ||
        first.messages.size < pageLimit
    var pages = 1
    while (!coveredBelow) {
        if (pages >= maxPages) break
        val currentMin = bySeq.keys.minOrNull() ?: break
        val page = try {
            fetch(0L, currentMin)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            break
        }
        pages++
        val rawMin = page.messages.minOfOrNull { it.seq }
        val beforeCount = bySeq.size
        addPage(page)
        when {
            // Nothing (left) below the current minimum: either the page
            // is empty or everything it carried sits at/below the
            // boundary — the interval above the boundary is now tiled.
            page.messages.isEmpty() -> coveredBelow = true
            bySeq.keys.minOrNull() == null -> coveredBelow = false
            bySeq.keys.minOrNull()!! <= oldBoundary + 1 -> coveredBelow = true
            // A short page is the server saying "that is all of them".
            page.messages.size < pageLimit -> coveredBelow = true
            // No progress (duplicate page or a page that does not reach
            // below where we already were): stop, stay retryable.
            rawMin == null || rawMin >= currentMin -> break
            bySeq.size == beforeCount -> break
        }
    }

    val upperOk = bySeq.keys.maxOrNull() == lockedUpper
    return IncrementalResult(
        messages = bySeq.values.sortedBy { it.seq },
        lockedUpper = lockedUpper,
        complete = coveredBelow && upperOk,
        running = running,
        config = config,
        timelineVersion = timelineVersion
    )
}
