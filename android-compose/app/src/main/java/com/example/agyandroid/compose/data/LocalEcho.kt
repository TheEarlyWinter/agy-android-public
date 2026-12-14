package com.example.agyandroid.compose.data

/**
 * Local-echo bookkeeping (v1.4.0 ghost bubble fix).
 *
 * An optimistic send is rendered as a seq-0 `Message` with the phone-side id
 * `local:<clientMessageId>`. Such a row is NOT history: it has no timeline
 * position, so every merge sorts it to the very bottom of the chat. It may
 * only survive while a live record owns it — the in-memory/prefs pending send
 * map. Once that record is gone (retired, rolled back, or never restored),
 * the bubble has nothing behind it and would sit at the bottom of the
 * conversation across every cold start. That is the reported bug: a much older
 * user line (history seq 1865 of 2553) pinned under the last row of a long
 * session.
 *
 * The rules below are pure so the JVM tests pin them without Android.
 */

/** Id prefix every optimistic echo carries; the rest is its clientMessageId. */
const val LOCAL_ECHO_ID_PREFIX = "local:"

/**
 * The clientMessageId a seq-0 optimistic echo carries, or "" when the row is
 * not an echo at all (real history, assistant/thought row, or a seq-0 row that
 * cannot be attributed to a send). Attribution matters: an echo without a
 * cmid can never be matched to a pending record, so it can never be owned.
 */
fun localEchoClientMessageId(message: Message): String {
    if (message.seq > 0L) return ""
    if (message.role != Role.User) return ""
    if (!message.id.startsWith(LOCAL_ECHO_ID_PREFIX)) return ""
    val cmid = message.id.removePrefix(LOCAL_ECHO_ID_PREFIX)
    // `local:<cid>:<counter>` (no cmid at send time) is still an echo, but
    // it is never owned by a pending record — callers treat "" as "orphan
    // unless the text itself proves delivery".
    return cmid
}

/** True when [message] is a seq-0 optimistic echo (see [localEchoClientMessageId]). */
fun isLocalEcho(message: Message): Boolean = localEchoClientMessageId(message).isNotEmpty()

/**
 * The seq-0 echoes [messages] no longer has an owner for.
 *
 * [ownedClientMessageIds] is the set of clientMessageIds the pending-send map
 * currently holds for this conversation. Everything not in it is an orphan:
 * the record it belonged to was retired without the echo being cleared (the
 * historical `PendingReconcile.Complete` arm) or the process died between the
 * two writes. Orphans are DELETED (store + LocalCache), never hidden: a hidden
 * row comes back on the next seed and the bubble reappears.
 */
fun unownedLocalEchoes(
    messages: List<Message>,
    ownedClientMessageIds: Set<String>
): List<Message> = messages.filter { message ->
    val cmid = localEchoClientMessageId(message)
    cmid.isNotEmpty() && cmid !in ownedClientMessageIds
}

/**
 * The durable-cache answer to "does history already hold this text as a
 * delivered user line, followed by a newer step?".
 *
 * [matchedSeq] is the newest seq>0 user row whose text equals the echo's,
 * [stepSeq] the oldest non-user row above it. Both 0 when absent.
 * `matchedSeq >= 1` proves the send landed durably (LocalCache only ever
 * stores seq>0 rows, so a match cannot be another echo).
 */
data class CachedTextProof(val matchedSeq: Long = 0L, val stepSeq: Long = 0L)

/**
 * Whether [proof] proves delivery for a send whose conversation already knew
 * [sinceSeq] rows. The echo's own text must sit ABOVE the send's baseline —
 * the trap the earlier review caught: an old identical line ("继续" sent
 * before) must never stand in for a fresh send — and a newer non-user row
 * must follow it, i.e. the host actually processed the turn.
 *
 * `sinceSeq == 0` (a legacy record written before the stamps existed) accepts
 * any matching row above zero: with no clock and no baseline the alternative
 * is a permanent ghost bubble, and the words are visibly in history anyway.
 */
fun cachedTextProvesDelivery(proof: CachedTextProof?, sinceSeq: Long): Boolean {
    if (proof == null) return false
    if (proof.matchedSeq <= 0L) return false
    if (proof.matchedSeq <= sinceSeq) return false
    return proof.stepSeq > proof.matchedSeq
}

/**
 * The baseline a send records as `baseSeq`: the highest seq the phone already
 * knew, from BOTH sides.
 *
 * The store alone is not enough (review): a sync that has already been
 * committed durably can still be missing from the store for a moment — the
 * cache write and the store merge are two steps — so a user who fires a second
 * identical message in that window would record a baseline BELOW the earlier
 * authoritative copy. The durable proof would then accept that older line as
 * "above the baseline" and, with an idle host and an aged record, quietly
 * retire a send that never arrived. Taking the max keeps the proof on the
 * strict side: a higher baseline can only make retirement harder.
 */
fun echoBaseSeq(storeMaxSeq: Long, cacheMaxSeq: Long): Long =
    maxOf(storeMaxSeq.coerceAtLeast(0L), cacheMaxSeq.coerceAtLeast(0L))

/**
 * How far the deep authoritative scan may walk (v1.4.0 ghost, round 2).
 *
 * The local cache is NOT evidence about a conversation's old rows: in a long
 * session the cache held 398 rows, seq 1945..2342, while the ghost's
 * real copy sat far below (the 160-row seed starts at 2183). So a proof that
 * only reads the cache can never fire for an old zombie. These two constants
 * bound the fallback walk over the bridge's authoritative history instead:
 * 400 rows a page, at most 50 pages (20 000 rows) — far past any conversation
 * this app has seen, and still a finite, one-time cost per zombie.
 */
const val HISTORY_SCAN_PAGE = 400
const val HISTORY_SCAN_MAX_PAGES = 50

/** Wall-clock budget for one deep scan, so a slow bridge cannot pin reconcile. */
const val HISTORY_SCAN_BUDGET_MS = 20_000L

/**
 * The scan's delivery proof from the rows fetched SO FAR: the newest stored
 * user row carrying this exact text above [sinceSeq], plus the oldest
 * non-user row above it. Null when either half is missing.
 *
 * Same rule as [cachedTextProvesDelivery] — the cache form — but over live
 * pages: a mid-conversation match is only proof if the host actually
 * processed the turn after it. Pages are walked newest-first, so the caller
 * accumulates rows and asks again after each page (a match near a page
 * boundary still sees its reply, because the reply arrived in an earlier
 * page and is already in the accumulator).
 */
fun historyTextProof(
    rows: List<Message>,
    text: String,
    sinceSeq: Long = 0L
): CachedTextProof? {
    val needle = text.trim()
    if (needle.isEmpty()) return null
    val match = rows.asSequence()
        .filter { it.role == Role.User && it.seq > sinceSeq && it.text.trim() == needle }
        .maxByOrNull { it.seq } ?: return null
    val step = rows.asSequence()
        .filter { it.role != Role.User && it.seq > match.seq }
        .minByOrNull { it.seq } ?: return null
    return CachedTextProof(matchedSeq = match.seq, stepSeq = step.seq)
}

/** What the walk does after one page: stop, and whether the scan is complete. */
data class HistoryScanStop(val complete: Boolean, val nextBefore: Long)

/**
 * The paging decision after a page of the deep scan.
 *
 * `complete` means the walk reached the conversation's FIRST row (or an empty
 * page): the whole history has been seen, so "no proof" is now real evidence
 * that the text never landed. A page-cap stop is NOT complete — the rows below
 * were simply never looked at, and claiming absence there would retire a
 * record on missing evidence.
 *
 * [HistoryScanStop.nextBefore] is the next `before_seq` (0 = stop). The oldest
 * row of the page is the exact boundary: `before_seq` is exclusive, so asking
 * for `< oldest` cannot return the same page twice.
 */
fun historyScanNext(pageRows: List<Message>, pagesFetched: Int): HistoryScanStop {
    if (pageRows.isEmpty()) return HistoryScanStop(complete = true, nextBefore = 0L)
    val oldest = pageRows.minOf { it.seq }
    if (oldest <= 1L) return HistoryScanStop(complete = true, nextBefore = 0L)
    if (pagesFetched >= HISTORY_SCAN_MAX_PAGES) return HistoryScanStop(complete = false, nextBefore = 0L)
    return HistoryScanStop(complete = false, nextBefore = oldest)
}

/**
 * The first of the two SQL statements behind [CachedTextProof]: the newest
 * stored user row carrying this exact text above the send's baseline. A match
 * can only be durable history, because LocalCache filters every write to
 * `seq > 0` — an echo is never stored.
 *
 * Kept pure (and pinned by tests) because the binding shape is what makes the
 * proof trustworthy: `role` is stored as the wire word ("user"/"assistant"/
 * "thought"/"tool"/"system"), and `seq` is an INTEGER column, so text-bound
 * args are converted by column affinity rather than compared as strings
 * (the trap [messagesPageQuery] documents).
 */
fun cachedTextMatchQuery(
    sourceWire: String,
    cid: String,
    text: String,
    sinceSeq: Long
): Pair<String, Array<String>> =
    "SELECT COALESCE(MAX(seq),0) FROM messages " +
        "WHERE source=? AND cid=? AND role='user' AND TRIM(text)=TRIM(?) AND seq>?" to
        arrayOf(sourceWire, cid, text, sinceSeq.toString())

/**
 * The second statement: the oldest non-user row ABOVE [matchedSeq]. It must be
 * relative to the match — taking the conversation's global MIN(non-user) would
 * miss a reply that comes after an earlier assistant row (assistant 5, user
 * text 10, assistant 11 ⇒ MIN is 5, and the real step at 11 never shows), a
 * false negative that would keep the ghost alive.
 */
fun cachedStepAfterQuery(
    sourceWire: String,
    cid: String,
    matchedSeq: Long
): Pair<String, Array<String>> =
    "SELECT COALESCE(MIN(seq),0) FROM messages " +
        "WHERE source=? AND cid=? AND role<>'user' AND seq>?" to
        arrayOf(sourceWire, cid, matchedSeq.toString())
