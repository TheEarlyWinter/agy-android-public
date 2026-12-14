package com.example.agyandroid.compose.data

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One conversation's place in every map: data source plus session id. */
data class ConvKey(val source: Source, val cid: String)

/** The assistant turn being written: deltas so far, and the thought of the moment. */
@Immutable
data class Streaming(
    val id: String = "",
    val text: String = "",
    val thought: String = "",
    val thoughtDone: Boolean = false,
    val atMs: Long = 0
)

/**
 * A send that never reached confirmed history, parked for manual
 * recovery (A06 round 3): the composer holds at most one draft, so
 * displaced sends live here with their own restore entry instead of
 * being dropped when the draft is occupied or several pile up.
 */
@Immutable
data class RecoveredSend(
    val clientMessageId: String = "",
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    val steer: Boolean = false
)

/**
 * One picture uploaded for the next prompt, waiting to be sent with it.
 * [localUri] is the picked content:// URI, kept so the optimistic echo can
 * preview the picture instantly until the server copy replaces it.
 */
@Immutable
data class Attachment(val id: String = "", val name: String = "", val localUri: String = "")

/** One session as the app knows it. */
@Immutable
data class ConversationState(
    val source: Source = Source.Desktop,
    val cid: String = "",
    val title: String = "",
    val messages: List<Message> = emptyList(),
    val stream: Streaming? = null,
    val config: SessionConfig = SessionConfig(),
    val sending: Boolean = false,
    val queued: Int = 0,
    val loaded: Boolean = false,
    val partial: Boolean = false,
    val err: String = "",
    val attachments: List<Attachment> = emptyList(),
    // Phase 8 anti-collision: the held-back draft text and the bridge's
    // reason, set when external_busy rolls an optimistic send back. Empty
    // text means no card is showing.
    val externalBusyText: String = "",
    val externalBusyMsg: String = "",
    // Client message ids of optimistic echoes the host has not yet
    // accepted (no prompt_ack) or replaced with its authoritative copy
    // (A06). Rendered as "待确认"; cleared on ack/consume/rollback.
    val unconfirmedEchoIds: Set<String> = emptySet(),
    // Sends displaced from the single composer draft, awaiting a manual
    // restore entry per item (A06 round 3). Each keeps its own text+files.
    val recoveredSends: List<RecoveredSend> = emptyList(),
    // Phase 10 (10.5.3): silent upward pagination state. loadingOlder keeps
    // the pager from firing twice for one boundary; loadOlderErr holds the
    // message the retry pill shows (empty = nothing to show, no placeholder).
    val loadingOlder: Boolean = false,
    val loadOlderErr: String = "",
    // Messages the bridge is holding because the desktop app is still busy
    // on this session (phase 10, 10.5.2). Text and attachment ids are kept
    // whole so a cancel can hand the exact message back to the composer.
    val queuedSends: List<QueuedSend> = emptyList(),
    // Review fix 2/3: newest queue mutation version applied for this
    // conversation. Versioned frames older than this are stale arrivals
    // (snapshot/event interleave) and are ignored; 0 = nothing versioned
    // seen yet (older bridge).
    val queueVersion: Long = 0,
    // Review fix 3 follow-up: bridge incarnation that produced the
    // queueVersion numbering. Versions restart at 1 per incarnation, so
    // only (epoch, version) together order events; an epoch change
    // demotes every held item to needs-confirm (its fate in the dead
    // incarnation is unprovable) and resets the counter.
    val queueEpoch: String = "",
    // Last applied version per retired queueId: a stale busy_queued
    // arriving after its cleared verdict must not resurrect the item.
    val retiredQueueVersions: Map<String, Long> = emptyMap(),
    // The desktop turn's todo checklist (update_steps / plan). Kept per
    // conversation — [ConvKey] already carries source+cid, so switching
    // chats can never leave one session's steps on another's bar. Empty
    // means "no checklist yet"; only a non-empty frame list ever writes it
    // (absent and [] both leave it alone — see [ChatStore.setSteps]).
    val steps: List<TodoStep> = emptyList()
)

/**
 * One message parked in the bridge's desktop-busy queue: [queueId] names it
 * for cancel_queued and for the desktop_queue_cleared receipt, [reason] is
 * the bridge's busy reason (desktop_running_step / desktop_pending_tool /
 * desktop_recent_write) or the clearing reason. Persisted across process
 * death by the controller (review fix 3) and re-aligned against the
 * bridge's queue_snapshot on the next subscribe.
 */
@Immutable
data class QueuedSend(
    val queueId: String = "",
    val clientMessageId: String = "",
    val text: String = "",
    val images: List<String> = emptyList(),
    val reason: String = "",
    val atMs: Long = 0,
    // Review fix 2: a withdraw (cancel or force) was requested and its
    // frame left the phone, but the bridge has not confirmed yet. The
    // card stays ("撤回中") until queue_cancel_result / the cleared
    // broadcast lands; a failed write clears this so the user can retry.
    val withdrawing: Boolean = false,
    // The pending withdraw came from "仍要另起一轮": on a canceled
    // confirmation the controller sends the replacement immediately.
    val forceAfterCancel: Boolean = false,
    // Review fix 3: the bridge provably does not hold this item (not_found
    // after a restart, or absent from the authoritative snapshot): the
    // content is kept for the user to restore, resend manually, or drop —
    // never auto-resent, never silently dropped.
    val needsConfirm: Boolean = false,
    // The dispatcher claimed it server-side (snapshot state=dispatching):
    // no longer cancellable, the turn is on its way.
    val dispatching: Boolean = false,
    // Rehydrated from local persistence after process death (review fix
    // 3): only restored items are demoted to needsConfirm when a snapshot
    // does not contain them.
    val restored: Boolean = false,
    // Last queue mutation version applied to THIS item (review fix 3
    // follow-up): out-of-order events for other items pass, stale
    // revisions for this item do not.
    val queueVersion: Long = 0
)

/** A waiting approval or question card; exactly one shows at a time, oldest first. */
sealed interface PendingCard {
    val id: String
    val atMs: Long

    data class PermissionCard(val req: PermissionRequest) : PendingCard {
        override val id: String get() = req.id
        override val atMs: Long get() = req.atMs
    }

    data class QuestionCard(val q: Question) : PendingCard {
        override val id: String get() = q.id
        override val atMs: Long get() = q.atMs
    }
}

/** The app's single immutable snapshot of what the bridge has said. */
@Immutable
data class StoreState(
    val source: Source = Source.Desktop,
    val sources: List<SourceInfo> = emptyList(),
    val sessions: Map<Source, List<SessionSummary>> = emptyMap(),
    val sessionsErr: Map<Source, String> = emptyMap(),
    val convs: Map<ConvKey, ConversationState> = emptyMap(),
    val perms: Map<String, PermissionRequest> = emptyMap(),
    val quests: Map<String, Question> = emptyMap(),
    val monitors: Map<ConvKey, MonitorStatus> = emptyMap(),
    val artifacts: Map<ConvKey, List<Artifact>> = emptyMap(),
    val artifactTexts: Map<String, String> = emptyMap(),
    val artifactTextErrors: Map<String, String> = emptyMap(),
    // Card ids whose reply was queued to the host but not yet
    // host-confirmed (A07): shown as submitting, never optimistically gone.
    val pendingSubmitting: Set<String> = emptySet(),
    val conn: ConnState = ConnState.Offline,
    val connErr: String = "",
    val generation: Long = 0,
    val lastTick: Long = 0,
    // Phase 10 (10.1 / 10.3): the last GET /api/v1/activity answer. Null
    // until the first fetch; activityFetchedAt stamps it (ms) and
    // activityErr holds the last failure so the inbox can say so without
    // throwing the previous answer away.
    val activity: ActivityResponse? = null,
    val activityFetchedAt: Long = 0,
    val activityErr: String = ""
)

/** Tool statuses that close a call; anything else is live work. */
private val TERMINAL_TOOL_STATUSES = setOf("completed", "complete", "done", "failed", "error", "cancelled", "canceled")

/**
 * Merges an incoming session config into the one already shown (v1.4.1,
 * fix 6.2): every axis keeps the incoming value when it has one, and the
 * previously known value otherwise. A cold bridge answers history with an
 * empty-occasionally-partial config; blindly replacing would blank the
 * model/thought the phone already knew into the empty placeholders.
 */
fun mergeSessionConfig(prev: SessionConfig, incoming: SessionConfig): SessionConfig =
    SessionConfig(
        model = incoming.model.ifEmpty { prev.model },
        thoughtLevel = incoming.thoughtLevel.ifEmpty { prev.thoughtLevel },
        mode = incoming.mode.ifEmpty { prev.mode },
        models = incoming.models.ifEmpty { prev.models },
        thoughtLevels = incoming.thoughtLevels.ifEmpty { prev.thoughtLevels },
        modes = incoming.modes.ifEmpty { prev.modes }
    )

/**
 * The app's single copy of the bridge's word. The WebSocket thread folds
 * frames in; Compose reads StateFlow snapshots. Every update replaces, never
 * edits in place, so a LazyColumn row already given a snapshot keeps it.
 * The folding rules mirror the old Go store exactly (stream merge into a
 * history-carried message, local-echo consumption, unread stamping on
 * turn_done, resolved cards found by messageId or card id).
 */
class ChatStore {
    private val _state = MutableStateFlow(StoreState())
    val state: StateFlow<StoreState> = _state.asStateFlow()

    private var localSeqCount = 0

    /**
     * Review fix 3: notified (outside the CAS transform) whenever a
     * conversation's queuedSends change, so the controller can persist
     * them across process death. Null in tests / pure-store use.
     */
    var onQueuedSendsChanged: ((ConvKey, List<QueuedSend>) -> Unit)? = null

    fun current(): StoreState = _state.value

    private fun update(transform: (StoreState) -> StoreState) {
        val callback = onQueuedSendsChanged
        if (callback == null) {
            _state.update(transform)
            return
        }
        val before = _state.value
        _state.update(transform)
        val after = _state.value
        for ((key, conv) in after.convs) {
            val prev = before.convs[key]?.queuedSends
            if (prev !== conv.queuedSends && prev != conv.queuedSends) {
                callback(key, conv.queuedSends)
            }
        }
        for (key in before.convs.keys - after.convs.keys) {
            callback(key, emptyList())
        }
    }

    private fun convOf(state: StoreState, key: ConvKey): ConversationState =
        state.convs[key] ?: ConversationState(source = key.source, cid = key.cid)

    private fun withConv(state: StoreState, key: ConvKey, conv: ConversationState): StoreState =
        state.copy(convs = state.convs + (key to conv))

    /**
     * Identity wipe (A16): every conversation, card, monitor, artifact
     * text and pending mark of the previous host goes. Only the chosen
     * source tab survives (it is a UI preference, not host data).
     */
    fun resetForUnpair() {
        update { StoreState(source = it.source) }
    }

    /**
     * Cache clear (audit A04): drops only what the on-disk cache held —
     * conversation histories, todo checklists, pagination state and the
     * cached session lists — while everything live survives: the
     * connection, pending approvals/questions and their submitting
     * marks, composer attachments and held-back drafts, queued sends
     * (needsConfirm included), recovered sends, the queue versioning,
     * and any conversation with a turn still running (kept whole).
     * Unpair remains [resetForUnpair]'s job; clearing the cache must
     * never pose as one. The generation bump retires fetches keyed to
     * the old baseline (the durable half of the fence is LocalCache's
     * write epoch).
     */
    fun clearCachedHistory() {
        update { state ->
            val convs = state.convs.mapValues { (_, conv) ->
                if (conv.sending || conv.stream != null) {
                    conv
                } else {
                    conv.copy(
                        messages = emptyList(),
                        loaded = false,
                        partial = false,
                        loadingOlder = false,
                        loadOlderErr = "",
                        steps = emptyList()
                    )
                }
            }
            state.copy(
                convs = convs,
                sessions = emptyMap(),
                sessionsErr = emptyMap(),
                generation = state.generation + 1
            )
        }
    }

    fun setSource(source: Source) {
        update { if (it.source == source) it else it.copy(source = source) }
    }

    fun setSources(list: List<SourceInfo>) {
        update { it.copy(sources = list.toList()) }
    }

    fun setConn(state: ConnState, err: Throwable? = null) {
        update {
            it.copy(
                conn = state,
                connErr = when {
                    err != null -> err.message ?: ""
                    state == ConnState.Online -> ""
                    else -> it.connErr
                }
            )
        }
    }

    /** Replaces one source's rows, keeping the newest assistant-reply stamp. */
    fun setSessions(src: Source, rows: List<SessionSummary>, err: String = "") {
        update { state ->
            val previousAssistant = state.sessions[src].orEmpty()
                .mapNotNull { if (it.lastAssistantAt > 0) it.cid to it.lastAssistantAt else null }
                .toMap()
            val copyRows = rows.map { row ->
                val stamped = row.copy(
                    source = row.source.ifEmpty { src.wire },
                    lastAssistantAt = maxOf(row.lastAssistantAt, previousAssistant[row.cid] ?: 0L)
                )
                if (hasPendingLocked(state, stamped.cid)) stamped.copy(pending = true) else stamped
            }
            state.copy(
                sessions = state.sessions + (src to copyRows),
                sessionsErr = if (err.isEmpty()) state.sessionsErr - src else state.sessionsErr + (src to err),
                generation = state.generation + 1
            )
        }
    }

    /** Seeds an empty list from the local cache (cold-start first paint). */
    fun seedSessions(src: Source, rows: List<SessionSummary>) {
        if (rows.isEmpty()) return
        update { state ->
            if (!state.sessions[src].isNullOrEmpty()) {
                state
            } else {
                state.copy(
                    sessions = state.sessions + (src to sortSessions(rows)),
                    generation = state.generation + 1
                )
            }
        }
    }

    /**
     * Inserts (or refreshes) one session row without touching the rest of
     * the list: the optimistic row for a just-created home session, so the
     * home launch resolution sees the binding immediately instead of
     * waiting for the next session/list round trip (v1.4.1, fix 5).
     */
    fun upsertSession(src: Source, row: SessionSummary) {
        if (row.cid.isEmpty()) return
        update { state ->
            val rows = state.sessions[src].orEmpty()
            val filled = row.copy(source = row.source.ifEmpty { src.wire })
            val nextRows = if (rows.any { it.cid == filled.cid }) {
                rows.map { if (it.cid == filled.cid) filled else it }
            } else {
                rows + filled
            }
            state.copy(
                sessions = state.sessions + (src to sortSessions(nextRows)),
                generation = state.generation + 1
            )
        }
    }

    fun open(src: Source, cid: String, title: String = "") {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val next = if (title.isNotEmpty()) conv.copy(title = title) else conv
            withConv(state, key, next)
        }
    }

    fun known(src: Source, cid: String): Boolean = current().convs.containsKey(ConvKey(src, cid))

    fun conversation(src: Source, cid: String): ConversationState =
        current().convs[ConvKey(src, cid)] ?: ConversationState(source = src, cid = cid)

    /**
     * Replaces a timeline with the authoritative tail returned by history.
     * Older seeded-cache rows (seq <= maxNewSeq) are dropped rather than
     * appended after the fresh tail — otherwise a long chat opened from
     * SQLite cache would bury new messages above stale cached rows. Only
     * unconsumed local echoes (seq == 0) and genuinely newer WS-pushed rows
     * (seq > maxNewSeq) survive, and the result is always kept in seq order.
     */
    fun setHistory(
        src: Source,
        cid: String,
        msgs: List<Message>,
        requestStartSeqs: Set<Long>? = null,
        rebuild: Boolean = false
    ) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val knownIds = msgs.map { it.id }.toSet()
            val knownSeqs = msgs.mapNotNull { if (it.seq > 0) it.seq else null }.toSet()
            val maxNewSeq = msgs.maxOfOrNull { it.seq } ?: 0L
            val pageMinSeq = knownSeqs.minOrNull()
            val consumed = BooleanArray(conv.messages.size)
            val carriedImages = mutableMapOf<Int, List<String>>()
            var unconfirmed = conv.unconfirmedEchoIds
            // Existing-first identity (review fix 1): a page row whose stable
            // seq/id is already in the conversation is a revision/backfill of
            // known history. It keeps its slot in the page below and must
            // never consume a local echo — an older same-text row would
            // otherwise swallow a newer identical pending send ("continue"
            // sent twice). Judged against the pre-page snapshot, not the
            // page itself, so a tail refetch of known rows consumes nothing.
            val preExistingIds = conv.messages.map { it.id }.toSet()
            val preExistingSeqs = conv.messages.mapNotNull { if (it.seq > 0) it.seq else null }.toSet()
            val maxKnownSeqBefore = preExistingSeqs.maxOrNull() ?: 0L
            for ((hi, historyMsg) in msgs.withIndex()) {
                if (historyMsg.role != Role.User) continue
                val alreadyKnown = (historyMsg.id.isNotEmpty() && historyMsg.id in preExistingIds) ||
                    (historyMsg.seq > 0 && historyMsg.seq in preExistingSeqs)
                if (alreadyKnown) continue
                for (i in conv.messages.indices) {
                    val local = conv.messages[i]
                    val matches = if (historyMsg.clientMessageId.isNotEmpty()) {
                        local.id == "local:${historyMsg.clientMessageId}"
                    } else {
                        // No cmid stamp: text match only within proof scope —
                        // the row lies beyond everything known before this
                        // page (a genuinely new arrival), or the echo was
                        // already acked by the host (prompt_ack retired its
                        // unconfirmed mark). An unconfirmed echo facing an
                        // older/backfilled row keeps its pending state.
                        local.role == Role.User && local.text == historyMsg.text &&
                            local.id.startsWith("local:") &&
                            (historyMsg.seq == 0L || historyMsg.seq > maxKnownSeqBefore ||
                                echoHostConfirmed(local, unconfirmed))
                    }
                    if (!consumed[i] && local.role == Role.User && local.id.startsWith("local:") && matches) {
                        consumed[i] = true
                        if (historyMsg.images.isEmpty() && local.images.isNotEmpty()) {
                            carriedImages[hi] = local.images
                        }
                        unconfirmed = unconfirmed - local.id.removePrefix("local:")
                        break
                    }
                }
            }
            val pageMsgs = msgs.mapIndexed { hi, m ->
                carriedImages[hi]?.let { m.copy(images = it) } ?: m
            }
            val candidates = conv.messages.filterIndexed { i, m ->
                if (m.id in knownIds || consumed[i]) return@filterIndexed false
                if (m.seq > 0 && m.seq in knownSeqs) return@filterIndexed false
                true
            }
            // A contiguous run directly below the page tiles with it (no
            // seam), so a seeded/paged window ending exactly at
            // pageMin-1 may stay; anything separated by a gap is dropped
            // as before (loadOlder can reach it contiguously from the page).
            val candidateSeqs = candidates.mapNotNull { if (it.seq > 0) it.seq else null }.toSet()
            val chainSeqs = mutableSetOf<Long>()
            if (pageMinSeq != null) {
                var s = pageMinSeq - 1
                while (s in candidateSeqs) {
                    chainSeqs += s
                    s--
                }
            }
            val extra = candidates.filter { m ->
                when {
                    // Unconsumed local/in-flight echoes always stay.
                    m.seq == 0L -> true
                    rebuild -> {
                        // History RESET (A03 round 2): every seq-bearing row
                        // present at rebuild start belongs to the dead
                        // timeline and goes — no maxNewSeq shelter for old
                        // high-seq rows, no contiguous tile. Only rows that
                        // arrived during the rebuild flight (absent from
                        // the start snapshot) are new-timeline live frames.
                        requestStartSeqs != null && m.seq !in requestStartSeqs
                    }
                    // Live WS arrivals strictly newer than this page stay.
                    maxNewSeq > 0L && m.seq > maxNewSeq -> true
                    // Rows that arrived after this history request started
                    // are real-time frames, not stale seed: an (even empty)
                    // authoritative page must never delete them. Rows
                    // already present at request start get no such shelter.
                    requestStartSeqs != null && m.seq !in requestStartSeqs -> true
                    // Contiguous tile below the page.
                    m.seq in chainSeqs -> true
                    else -> false
                }
            }
            var merged = (pageMsgs + extra).sortedWith { a, b ->
                when {
                    a.seq == 0L && b.seq != 0L -> 1
                    b.seq == 0L && a.seq != 0L -> -1
                    else -> a.seq.compareTo(b.seq)
                }
            }
            var stream = conv.stream
            if (stream != null && stream.id in knownIds) {
                merged = merged.map { entry ->
                    if (entry.id != stream.id) {
                        entry
                    } else {
                        entry.copy(
                            text = if (stream.text.startsWith(entry.text)) stream.text else entry.text,
                            thought = if (stream.thought.startsWith(entry.thought)) stream.thought else entry.thought
                        )
                    }
                }
                stream = null
            }
            if (stream != null && stream.text.isEmpty() && stream.thought.isEmpty()) stream = null
            // A rebuild discards the dead timeline's live stream too.
            if (rebuild && stream != null && stream.id !in knownIds) stream = null
            withConv(
                state, key,
                conv.copy(
                    messages = merged, stream = stream, loaded = true, partial = false, err = "",
                    unconfirmedEchoIds = unconfirmed
                )
            )
        }
    }

    fun seedConversation(src: Source, cid: String, msgs: List<Message>, partial: Boolean) {
        if (msgs.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.messages.isEmpty()) {
                withConv(state, key, conv.copy(messages = msgs.toList(), partial = partial))
            } else {
                // A sync/WS coroutine won the race and already landed rows:
                // the cache seed must not be discarded wholesale (its
                // older prefix would become unreachable), so fold in only
                // the rows older than everything already present. Loaded
                // stays as it was — a seed is never an authoritative page.
                val currentMinSeq = conv.messages.mapNotNull { if (it.seq > 0) it.seq else null }.minOrNull()
                val older = msgs.filter { it.seq > 0 && (currentMinSeq == null || it.seq < currentMinSeq) }
                if (older.isEmpty()) {
                    state
                } else {
                    val merged = mergeMessagesInto(conv, older)
                    val firstSeq = merged.messages.firstOrNull()?.seq ?: 0L
                    withConv(
                        state, key,
                        merged.copy(
                            loaded = conv.loaded,
                            partial = conv.partial || partial || firstSeq > 1
                        )
                    )
                }
            }
        }
    }

    /**
     * Applies a host-confirmed running flag from a completed history sync
     * (A04). `running == true` only re-asserts sending (the stream stays).
     * `running == false` is terminal proof for the turn this conversation
     * believed was in flight: the stream is folded into the messages
     * (or dropped when the page already carries its final form), queued
     * steers are cleared, and that turn's stale approval/question cards
     * are removed. Callers must only pass a flag they actually received
     * from the host for the current connection/turn epoch — a missing
     * flag (old bridge) never reaches here, so nothing is faked.
     */
    fun calibrateRunning(src: Source, cid: String, running: Boolean, pageMessages: List<Message>) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (running) {
                withConv(state, key, conv.copy(sending = true))
            } else {
                val wasSending = conv.sending
                var nextConv = conv
                val stream = conv.stream
                if (stream != null) {
                    val pageIds = pageMessages.map { it.id }.toSet()
                    nextConv = if (stream.id in pageIds) {
                        val folded = nextConv.messages.map { entry ->
                            if (entry.id != stream.id) {
                                entry
                            } else {
                                entry.copy(
                                    text = if (stream.text.startsWith(entry.text)) stream.text else entry.text,
                                    thought = if (stream.thought.startsWith(entry.thought)) stream.thought else entry.thought
                                )
                            }
                        }
                        nextConv.copy(messages = folded, stream = null)
                    } else {
                        flushStream(nextConv)
                    }
                }
                nextConv = nextConv.copy(sending = false, queued = 0)
                var nextState = withConv(state, key, nextConv)
                nextState.activity?.let { act ->
                    val trimmedRunning = act.running.filterNot { it.source == src.wire && it.cid == cid }
                    if (trimmedRunning.size != act.running.size) {
                        nextState = nextState.copy(activity = act.copy(running = trimmedRunning))
                    }
                }
                if (wasSending) {
                    // The finished turn's cards are stale now; a card the
                    // host still holds belongs to a live turn, which a
                    // confirmed not-running sync just ruled out for the
                    // turn we were tracking.
                    val stalePerms = nextState.perms.filterValues { it.sessionId == cid }
                    val staleQuests = nextState.quests.filterValues { it.sessionId == cid }
                    if (stalePerms.isNotEmpty() || staleQuests.isNotEmpty()) {
                        nextState = nextState.copy(
                            perms = nextState.perms - stalePerms.keys,
                            quests = nextState.quests - staleQuests.keys
                        )
                        nextState = clearPending(nextState, cid)
                    }
                }
                nextState
            }
        }
    }

    /** Folds a since_seq page in: deduped by seq (then id), kept in seq order. */
    fun mergeIncremental(src: Source, cid: String, msgs: List<Message>) {
        if (msgs.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            withConv(state, key, mergeMessagesInto(convOf(state, key), msgs))
        }
    }

    /**
     * True when the host already accepted this echo (prompt_ack retired its
     * unconfirmed mark) or it carries no client id at all (legacy local
     * echoes). Only such echoes may be matched by an unstamped server row
     * on text alone; an unconfirmed echo needs the beyond-known-tail proof
     * in [mergeMessagesInto]/setHistory instead.
     */
    private fun echoHostConfirmed(local: Message, unconfirmed: Set<String>): Boolean =
        local.clientMessageId.isEmpty() || local.clientMessageId !in unconfirmed

    /** One merge used by since_seq pages and history_sync increments alike. */
    private fun mergeMessagesInto(conv: ConversationState, msgs: List<Message>): ConversationState {
        if (msgs.isEmpty()) return conv
        val merged = conv.messages.toMutableList()
        var unconfirmed = conv.unconfirmedEchoIds
        // Existing-first identity (review fix 1): judge every incoming row
        // against the timeline as it stood before this batch. A row whose
        // stable seq/id is already present is a revision/backfill of known
        // history: it updates that slot and NEVER consumes a local echo.
        // (The old order consumed echoes by text first, so re-delivering an
        // old "continue" row swallowed a newer identical pending send and
        // left two rows sharing one seq.) Echo consumption runs only for
        // rows proven new: strictly by clientMessageId when stamped, else
        // by text only when the row lies beyond the pre-batch known tail
        // or the echo was already host-confirmed. Evidence insufficient
        // (older page, unconfirmed echo) keeps the echo pending.
        val maxKnownSeqAtStart = conv.messages.mapNotNull { if (it.seq > 0) it.seq else null }
            .maxOrNull() ?: 0L
        val indexBySeq = mutableMapOf<Long, Int>()
        val indexById = mutableMapOf<String, Int>()
        for (i in merged.indices) {
            val existing = merged[i]
            if (existing.seq > 0) indexBySeq[existing.seq] = i
            if (existing.id.isNotEmpty()) indexById[existing.id] = i
        }
        for (message in msgs) {
            val existingIdx = when {
                message.seq > 0 && indexBySeq.containsKey(message.seq) -> indexBySeq[message.seq]
                message.id.isNotEmpty() && indexById.containsKey(message.id) -> indexById[message.id]
                else -> null
            }
            if (existingIdx != null) {
                val slot = merged[existingIdx]
                var updated = message
                if (updated.id.isEmpty()) updated = updated.copy(id = slot.id)
                if (updated.role == Role.User && updated.images.isEmpty() && slot.images.isNotEmpty()) {
                    updated = updated.copy(images = slot.images)
                }
                if (merged[existingIdx] != updated) {
                    merged[existingIdx] = updated
                }
                continue
            }
            if (message.role == Role.User) {
                val echoIdx = if (message.clientMessageId.isNotEmpty()) {
                    merged.indexOfFirst { it.id == "local:${message.clientMessageId}" }
                } else {
                    val beyondKnownTail = message.seq == 0L || message.seq > maxKnownSeqAtStart
                    merged.indexOfFirst {
                        it.role == Role.User && it.id.startsWith("local:") &&
                            it.text == message.text &&
                            (beyondKnownTail || echoHostConfirmed(it, unconfirmed))
                    }
                }
                if (echoIdx >= 0) {
                    val echo = merged[echoIdx]
                    merged[echoIdx] = if (message.images.isEmpty() && echo.images.isNotEmpty()) {
                        message.copy(images = echo.images)
                    } else {
                        message
                    }
                    indexById.remove(echo.id)
                    if (message.seq > 0) indexBySeq[message.seq] = echoIdx
                    if (message.id.isNotEmpty()) indexById[message.id] = echoIdx
                    unconfirmed = unconfirmed - echo.id.removePrefix("local:")
                    if (message.clientMessageId.isNotEmpty()) {
                        unconfirmed = unconfirmed - message.clientMessageId
                    }
                    continue
                }
            }
            val newIdx = merged.size
            merged += message
            if (message.seq > 0) indexBySeq[message.seq] = newIdx
            if (message.id.isNotEmpty()) indexById[message.id] = newIdx
        }
        merged.sortWith { a, b ->
            when {
                a.seq == 0L && b.seq != 0L -> 1 // local echoes stay at the tail
                b.seq == 0L && a.seq != 0L -> -1
                else -> a.seq.compareTo(b.seq)
            }
        }
        return conv.copy(messages = merged, loaded = true, unconfirmedEchoIds = unconfirmed)
    }

    fun prependOlder(src: Source, cid: String, msgs: List<Message>) {
        if (msgs.isEmpty()) {
            update { state ->
                val key = ConvKey(src, cid)
                withConv(state, key, convOf(state, key).copy(partial = false))
            }
            return
        }
        mergeIncremental(src, cid, msgs)
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(state, key, conv.copy(partial = conv.messages.isNotEmpty() && conv.messages.first().seq > 1))
        }
    }

    /**
     * Silent upward pagination state (phase 10, 10.5.3). Starting a fetch
     * clears the previous error, so the retry pill disappears the moment a
     * new attempt is actually in flight; finishing restores the flag
     * without touching the messages.
     */
    fun setLoadingOlder(src: Source, cid: String, loading: Boolean) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.loadingOlder == loading && (loading || conv.loadOlderErr.isEmpty())) {
                state
            } else {
                withConv(
                    state, key,
                    conv.copy(loadingOlder = loading, loadOlderErr = if (loading) "" else conv.loadOlderErr)
                )
            }
        }
    }

    fun setLoadOlderError(src: Source, cid: String, msg: String) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (!conv.loadingOlder && conv.loadOlderErr == msg) {
                state
            } else {
                withConv(state, key, conv.copy(loadingOlder = false, loadOlderErr = msg))
            }
        }
    }

    fun clearLoadOlderError(src: Source, cid: String) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.loadOlderErr.isEmpty()) state else withConv(state, key, conv.copy(loadOlderErr = ""))
        }
    }

    fun setPartial(src: Source, cid: String, partial: Boolean) {
        update { state ->
            val key = ConvKey(src, cid)
            withConv(state, key, convOf(state, key).copy(partial = partial))
        }
    }

    /**
     * Echoes a just-sent user line at once under a phone-side id. [images]
     * carries the picks' local content:// previews; the server message that
     * replaces this echo brings the .user_uploaded/ paths in its place.
     */
    fun appendLocalUser(
        src: Source,
        cid: String,
        text: String,
        images: List<String> = emptyList(),
        clientMessageId: String = ""
    ) {
        localSeqCount++
        val id = if (clientMessageId.isNotEmpty()) {
            "local:$clientMessageId"
        } else {
            "local:$cid:$localSeqCount"
        }
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(
                state, key,
                conv.copy(
                    messages = conv.messages + Message(
                        id = id, role = Role.User, text = text,
                        images = images.toList(), clientMessageId = clientMessageId
                    ),
                    unconfirmedEchoIds = if (clientMessageId.isNotEmpty()) {
                        conv.unconfirmedEchoIds + clientMessageId
                    } else {
                        conv.unconfirmedEchoIds
                    }
                )
            )
        }
    }

    /** Host accepted the send (prompt_ack): the echo is no longer pending. */
    fun confirmEcho(src: Source, cid: String, clientMessageId: String) {
        if (clientMessageId.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (clientMessageId !in conv.unconfirmedEchoIds) {
                state
            } else {
                withConv(state, key, conv.copy(unconfirmedEchoIds = conv.unconfirmedEchoIds - clientMessageId))
            }
        }
    }

    /**
     * Rolls back one optimistic echo after a host rejection (A06).
     * Returns true when the echo was still local (not yet replaced by a
     * server copy) — the caller may then restore draft/attachments.
     * [clearSending] is for the prompt path; a steer rejection leaves the
     * running turn's sending state alone and just drops the queued count.
     */
    fun rollbackLocalEcho(
        src: Source,
        cid: String,
        clientMessageId: String,
        clearSending: Boolean
    ): Boolean {
        if (clientMessageId.isEmpty()) return false
        var existed = false
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val idx = conv.messages.indexOfFirst { it.id == "local:$clientMessageId" }
            if (idx < 0) {
                state
            } else {
                existed = true
                val next = conv.copy(
                    messages = conv.messages.filterIndexed { i, _ -> i != idx },
                    unconfirmedEchoIds = conv.unconfirmedEchoIds - clientMessageId,
                    sending = if (clearSending) false else conv.sending,
                    queued = if (clearSending) conv.queued else maxOf(0, conv.queued - 1)
                )
                withConv(state, key, next)
            }
        }
        return existed
    }

    /**
     * Drops the seq-0 optimistic echoes no pending record owns any more
     * (v1.4.0 ghost bubble). Returns the clientMessageIds removed, so the
     * caller can mirror the delete into LocalCache.
     *
     * Distinct from [rollbackLocalEcho] on purpose: that one is the rejection
     * path (one known cmid, restores the draft), this one is the reconciliation
     * sweep that may hit rows whose record is long gone — including echoes
     * restored from prefs by a build that predates this check. A removed row
     * also loses its unconfirmed mark: nothing is left to confirm.
     */
    fun dropUnownedLocalEchoes(
        src: Source,
        cid: String,
        ownedClientMessageIds: Set<String>
    ): List<String> {
        var removed = emptyList<String>()
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.messages.isEmpty()) return@update state
            val orphans = unownedLocalEchoes(conv.messages, ownedClientMessageIds)
            if (orphans.isEmpty()) return@update state
            val orphanIds = orphans.map { it.id }.toSet()
            removed = orphans.map { localEchoClientMessageId(it) }
            withConv(
                state, key,
                conv.copy(
                    messages = conv.messages.filterNot { it.id in orphanIds },
                    unconfirmedEchoIds = conv.unconfirmedEchoIds - removed.toSet()
                )
            )
        }
        return removed
    }

    /** Parks displaced sends for manual recovery (A06 round 3), deduped by id. */
    fun addRecoveredSends(src: Source, cid: String, items: List<RecoveredSend>) {
        if (items.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val known = conv.recoveredSends.map { it.clientMessageId }.toSet()
            val fresh = items.filter { it.clientMessageId.isNotEmpty() && it.clientMessageId !in known }
            if (fresh.isEmpty()) {
                state
            } else {
                withConv(state, key, conv.copy(recoveredSends = conv.recoveredSends + fresh))
            }
        }
    }

    /** Removes and returns one parked send (manual restore/discard). */
    fun takeRecoveredSend(src: Source, cid: String, clientMessageId: String): RecoveredSend? {
        var taken: RecoveredSend? = null
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val item = conv.recoveredSends.firstOrNull { it.clientMessageId == clientMessageId }
            if (item == null) {
                state
            } else {
                taken = item
                withConv(
                    state, key,
                    conv.copy(recoveredSends = conv.recoveredSends.filterNot { it.clientMessageId == clientMessageId })
                )
            }
        }
        return taken
    }

    fun setConfig(src: Source, cid: String, config: SessionConfig) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            // Merge, never blind-replace (v1.4.1): an empty answer from a
            // cold bridge must not erase axes the phone already knows.
            withConv(state, key, conv.copy(config = mergeSessionConfig(conv.config, config)))
        }
    }

    fun setSending(src: Source, cid: String, sending: Boolean) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(state, key, conv.copy(sending = sending, queued = if (sending) conv.queued else 0))
        }
    }

    fun addQueued(src: Source, cid: String, n: Int) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(state, key, conv.copy(queued = conv.queued + n))
        }
    }

    fun setConvErr(src: Source, cid: String, msg: String) {
        update { state ->
            val key = ConvKey(src, cid)
            withConv(state, key, convOf(state, key).copy(err = msg))
        }
    }

    /**
     * Replaces one conversation's todo checklist with the host's newest
     * whole list (`update_steps` carries the full replacement, never a
     * delta). An empty list is ignored: the wire has no "cleared" event
     * (`omitempty`), so [] is indistinguishable from "the host said
     * nothing" and keeping the bar is the honest reading. Only the named
     * conversation is touched — steps live on [ConversationState], keyed by
     * source+cid, so a checklist can never bleed from one chat to another.
     */
    fun setSteps(src: Source, cid: String, steps: List<TodoStep>) {
        if (steps.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.steps == steps) state else withConv(state, key, conv.copy(steps = steps))
        }
    }

    /**
     * Review C: drops every conversation error that only described a dead
     * transport ([isTransient] decides). Called when the socket is back
     * online, so a "未连接" left over from a failed send cannot sit under
     * the composer for the rest of the session. Business messages the
     * user must still act on are kept — the predicate never matches them.
     */
    fun clearTransientConvErrs(isTransient: (String) -> Boolean) {
        update { state ->
            var touched = false
            val next = state.convs.mapValues { (_, conv) ->
                if (conv.err.isNotEmpty() && isTransient(conv.err)) {
                    touched = true
                    conv.copy(err = "")
                } else {
                    conv
                }
            }
            if (!touched) state else state.copy(convs = next)
        }
    }

    fun addAttachment(src: Source, cid: String, id: String, name: String, localUri: String = "") {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(
                state, key,
                conv.copy(attachments = conv.attachments + Attachment(id, name, localUri))
            )
        }
    }

    fun clearAttachments(src: Source, cid: String) {
        update { state ->
            val key = ConvKey(src, cid)
            withConv(state, key, convOf(state, key).copy(attachments = emptyList()))
        }
    }

    fun attachmentIds(src: Source, cid: String): List<String> =
        conversation(src, cid).attachments.map { it.id }

    /** Restores a rolled-back send's attachments (external_busy, phase 8). */
    fun setAttachments(src: Source, cid: String, list: List<Attachment>) {
        update { state ->
            val key = ConvKey(src, cid)
            withConv(state, key, convOf(state, key).copy(attachments = list.toList()))
        }
    }

    /** Dismisses the anti-collision card; draft and attachments stay put. */
    fun clearExternalBusy(src: Source, cid: String) {
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.externalBusyText.isEmpty() && conv.externalBusyMsg.isEmpty()) {
                state
            } else {
                withConv(state, key, conv.copy(externalBusyText = "", externalBusyMsg = ""))
            }
        }
    }

    /**
     * Parks one message in the desktop-busy queue (phase 10, 10.5.2) and
     * removes the optimistic echo it replaces: the message did NOT fail, it
     * is being held, so the send button must go live again and the text must
     * survive in [QueuedSend] for a cancel to hand back.
     */
    fun enqueueQueuedSend(src: Source, cid: String, item: QueuedSend) {
        update { state -> enqueueLocked(state, src, cid, item) }
    }

    /** The enqueue rule, shared by [enqueueQueuedSend] and [applyFrame]. */
    private fun enqueueLocked(
        state: StoreState,
        src: Source,
        cid: String,
        item: QueuedSend,
        queueVersion: Long = 0
    ): StoreState {
        val key = ConvKey(src, cid)
        val conv = convOf(state, key)
        val echoId = "local:${item.clientMessageId}"
        val hasEcho = item.clientMessageId.isNotEmpty() &&
            conv.messages.any { it.id == echoId }
        val existing = conv.queuedSends.firstOrNull {
            item.queueId.isNotEmpty() && it.queueId == item.queueId
        }
        val merged = if (existing != null) {
            // Re-announcement of a known id (resubscribe replay): refresh
            // the server-owned fields, keep local intent flags.
            conv.queuedSends.map {
                if (it.queueId == item.queueId) {
                    item.copy(
                        withdrawing = it.withdrawing,
                        forceAfterCancel = it.forceAfterCancel,
                        needsConfirm = it.needsConfirm,
                        restored = it.restored
                    )
                } else it
            }
        } else {
            conv.queuedSends + item
        }
        return withConv(
            state, key,
            conv.copy(
                messages = if (hasEcho) conv.messages.filterNot { it.id == echoId } else conv.messages,
                unconfirmedEchoIds = conv.unconfirmedEchoIds - item.clientMessageId,
                // The turn is not ours any more: the queue row is the only
                // sign that something is pending, so the composer must not
                // look busy (no fake-dead send button).
                sending = false,
                queued = maxOf(0, conv.queued - 1),
                queuedSends = merged,
                queueVersion = maxOf(conv.queueVersion, queueVersion)
            )
        )
    }

    /**
     * Bridge-incarnation prelude for one queue frame (review fix 3
     * follow-up): a frame whose epoch differs from the conversation's
     * starts a new numbering; everything held from the dead incarnation
     * is unprovable (executed? canceled? lost?) and demotes to
     * needs-confirm — live items included, phone restart or not. The
     * withdraw intent survives so the post-snapshot retry can still ask
     * the new incarnation for a verdict. A first versioned frame (conv
     * epoch still blank) just adopts the epoch.
     */
    private fun queueEpochPrelude(conv: ConversationState, frameEpoch: String): ConversationState {
        if (frameEpoch.isEmpty() || frameEpoch == conv.queueEpoch) return conv
        if (conv.queueEpoch.isEmpty()) return conv.copy(queueEpoch = frameEpoch)
        return conv.copy(
            queueEpoch = frameEpoch,
            queueVersion = 0,
            retiredQueueVersions = emptyMap(),
            queuedSends = conv.queuedSends.map {
                it.copy(needsConfirm = true, dispatching = false)
            }
        )
    }

    private fun epochChangedFrom(conv: ConversationState, frameEpoch: String): Boolean =
        frameEpoch.isNotEmpty() && conv.queueEpoch.isNotEmpty() && frameEpoch != conv.queueEpoch

    /**
     * Marks one queued item withdraw-pending (review fix 2): the card
     * stays on screen as 撤回中 until the bridge confirms. Idempotent —
     * a second tap while already withdrawing changes nothing.
     */
    fun markQueuedWithdrawing(
        src: Source, cid: String, queueId: String, forceAfterCancel: Boolean
    ) {
        if (queueId.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            if (conv.queuedSends.none {
                    it.queueId == queueId && !it.dispatching
                }
            ) {
                state
            } else {
                withConv(
                    state, key,
                    conv.copy(queuedSends = conv.queuedSends.map {
                        if (it.queueId == queueId && !it.dispatching) {
                            it.copy(withdrawing = true, forceAfterCancel = forceAfterCancel)
                        } else it
                    })
                )
            }
        }
    }

    /** Withdraw-write failed (or was refused): back to plain cancellable. */
    fun clearQueuedWithdrawing(src: Source, cid: String, queueId: String) {
        if (queueId.isEmpty()) return
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            withConv(
                state, key,
                conv.copy(queuedSends = conv.queuedSends.map {
                    if (it.queueId == queueId) {
                        it.copy(withdrawing = false, forceAfterCancel = false)
                    } else it
                })
            )
        }
    }

    /**
     * Retires one queued message (dispatched, canceled or timed out — the
     * reason does not matter here, nothing may be left behind). Returns the
     * removed entry so the caller can restore its text and pictures.
     */
    fun takeQueuedSend(src: Source, cid: String, queueId: String): QueuedSend? {
        var taken: QueuedSend? = null
        update { state ->
            val key = ConvKey(src, cid)
            val conv = convOf(state, key)
            val idx = conv.queuedSends.indexOfFirst { queueId.isNotEmpty() && it.queueId == queueId }
            if (idx < 0) {
                state
            } else {
                taken = conv.queuedSends[idx]
                withConv(
                    state, key,
                    conv.copy(queuedSends = conv.queuedSends.filterIndexed { i, _ -> i != idx })
                )
            }
        }
        return taken
    }

    /** Reads one queued message without retiring it. */
    fun queuedSendOf(src: Source, cid: String, queueId: String): QueuedSend? =
        conversation(src, cid).queuedSends.firstOrNull { queueId.isNotEmpty() && it.queueId == queueId }

    fun setMonitorFor(src: Source, cid: String, monitor: MonitorStatus) {
        update { it.copy(monitors = it.monitors + (ConvKey(src, cid) to monitor)) }
    }

    /**
     * Stores one GET /api/v1/activity answer (phase 10, 10.3). The failure
     * message is cleared on success; a failure keeps the previous answer so
     * the inbox can show stale-but-real cards instead of blanking.
     */
    fun setActivity(res: ActivityResponse, fetchedAtMs: Long = System.currentTimeMillis()) {
        update { it.copy(activity = res, activityFetchedAt = fetchedAtMs, activityErr = "") }
    }

    fun setActivityErr(msg: String) {
        update { if (it.activityErr == msg) it else it.copy(activityErr = msg) }
    }

    /** Badge count: everything waiting on the user, across both sources. */
    fun pendingFromActivity(): Int {
        val activity = current().activity ?: return pendingAnywhere()
        return activity.permissions.size + activity.questions.size
    }

    fun setArtifactsFor(src: Source, cid: String, list: List<Artifact>) {
        update { it.copy(artifacts = it.artifacts + (ConvKey(src, cid) to list.toList())) }
    }

    fun setArtifactText(src: Source, cid: String, rel: String, text: String) {
        update {
            val key = artifactKey(src, cid, rel)
            // Bounded preview cache (A14): eldest entries evict past a
            // count cap or a total-size cap (chars as a cheap byte proxy).
            var texts = it.artifactTexts + (key to text)
            while (texts.size > ARTIFACT_TEXT_MAX_ENTRIES ||
                texts.values.sumOf { v -> v.length } > ARTIFACT_TEXT_MAX_CHARS
            ) {
                val eldest = texts.keys.firstOrNull() ?: break
                if (eldest == key && texts.size == 1) break
                texts = texts - eldest
            }
            it.copy(
                artifactTexts = texts,
                artifactTextErrors = it.artifactTextErrors - key
            )
        }
    }

    fun artifactText(src: Source, cid: String, rel: String): String? =
        current().artifactTexts[artifactKey(src, cid, rel)]

    /** Snapshot-reading variants for composables already subscribed to [StoreState]. */
    fun artifactTextIn(state: StoreState, src: Source, cid: String, rel: String): String? =
        state.artifactTexts[artifactKey(src, cid, rel)]

    fun artifactTextErrorIn(state: StoreState, src: Source, cid: String, rel: String): String? =
        state.artifactTextErrors[artifactKey(src, cid, rel)]

    fun setArtifactTextError(src: Source, cid: String, rel: String, error: String) {
        update { it.copy(artifactTextErrors = it.artifactTextErrors + (artifactKey(src, cid, rel) to error)) }
    }

    fun clearArtifactTextError(src: Source, cid: String, rel: String) {
        update {
            val key = artifactKey(src, cid, rel)
            if (key in it.artifactTextErrors) {
                it.copy(artifactTextErrors = it.artifactTextErrors - key)
            } else {
                it
            }
        }
    }

    fun artifactTextError(src: Source, cid: String, rel: String): String? =
        current().artifactTextErrors[artifactKey(src, cid, rel)]

    private fun artifactKey(src: Source, cid: String, rel: String): String =
        "${src.wire}\u0000$cid\u0000$rel"

    companion object {
        const val ARTIFACT_TEXT_MAX_ENTRIES = 24
        const val ARTIFACT_TEXT_MAX_CHARS = 8_000_000
    }

    fun resolvePermission(id: String) {
        update { state ->
            val cid = state.perms[id]?.sessionId ?: ""
            clearPending(
                state.copy(perms = state.perms - id, pendingSubmitting = state.pendingSubmitting - id),
                cid
            )
        }
    }

    fun resolveQuestion(id: String) {
        update { state ->
            val cid = state.quests[id]?.sessionId ?: ""
            clearPending(
                state.copy(quests = state.quests - id, pendingSubmitting = state.pendingSubmitting - id),
                cid
            )
        }
    }

    /** Reply queued to the host, not yet host-confirmed (A07). */
    fun markPendingSubmitting(id: String) {
        if (id.isEmpty()) return
        update { it.copy(pendingSubmitting = it.pendingSubmitting + id) }
    }

    fun clearPendingSubmitting(id: String) {
        update { if (id in it.pendingSubmitting) it.copy(pendingSubmitting = it.pendingSubmitting - id) else it }
    }

    fun pendingSubmitting(id: String): Boolean = id in current().pendingSubmitting

    /**
     * Reconciles one conversation's cards against the host's
     * authoritative pending snapshot (A07): cards absent from the
     * snapshot are gone (resolved elsewhere, timed out, process died),
     * present ones are (re)installed. Submitting marks survive only for
     * ids the host still lists.
     */
    fun reconcilePending(src: Source, cid: String, perms: List<PermissionRequest>, quests: List<Question>) {
        update { state ->
            val stalePermIds = state.perms.values
                .filter { it.sessionId == cid && (it.source.isEmpty() || it.source == src.wire) }
                .map { it.id }.toSet()
            val staleQuestIds = state.quests.values
                .filter { it.sessionId == cid && (it.source.isEmpty() || it.source == src.wire) }
                .map { it.id }.toSet()
            var next = state.copy(
                perms = state.perms - stalePermIds,
                quests = state.quests - staleQuestIds
            )
            val filledPerms = mutableListOf<PermissionRequest>()
            val filledQuests = mutableListOf<Question>()
            for (p in perms) {
                val filled = p.copy(
                    source = p.source.ifEmpty { src.wire },
                    sessionId = p.sessionId.ifEmpty { cid }
                )
                filledPerms += filled
                next = next.copy(perms = next.perms + (filled.id to filled))
            }
            for (q in quests) {
                val filled = q.copy(
                    source = q.source.ifEmpty { src.wire },
                    sessionId = q.sessionId.ifEmpty { cid }
                )
                filledQuests += filled
                next = next.copy(quests = next.quests + (filled.id to filled))
            }
            // Keep the activity snapshot's slice for this session in step
            // (v1.4.1): the home badges derive pending counts from it, so a
            // reconcile that only fixed the card maps left them stale.
            next.activity?.let { act ->
                val title = sessionTitleLocked(state, src.wire, cid)
                val keepPerms = act.permissions.filterNot {
                    it.cid == cid && (it.source.isEmpty() || it.source == src.wire)
                }
                val keepQuests = act.questions.filterNot {
                    it.cid == cid && (it.source.isEmpty() || it.source == src.wire)
                }
                next = next.copy(
                    activity = act.copy(
                        permissions = keepPerms + filledPerms.map { filled ->
                            PendingPermissionItem(
                                source = filled.source, cid = filled.sessionId,
                                sessionTitle = title, request = filled
                            )
                        },
                        questions = keepQuests + filledQuests.map { filled ->
                            PendingQuestionItem(
                                source = filled.source, cid = filled.sessionId,
                                sessionTitle = title, question = filled
                            )
                        }
                    )
                )
            }
            val liveIds = next.perms.keys + next.quests.keys
            next = next.copy(pendingSubmitting = next.pendingSubmitting.intersect(liveIds))
            next = if (perms.isEmpty() && quests.isEmpty()) clearPending(next, cid) else markPending(next, cid)
            next
        }
    }

    /** Folds one server frame into the store, as the Go ApplyFrame does. */
    fun applyFrame(frameIn: ServerFrame) {
        update { state ->
            var frame = frameIn
            if (!Source.isValid(frame.source)) {
                frame = frame.copy(source = sourceOfLocked(state, frame.cid).wire)
            }
            val source = Source.fromWire(frame.source) ?: state.source
            val key = ConvKey(source, frame.cid)
            var next = state
            when (frame.type) {
                SERVER_TEXT_DELTA -> {
                    val conv = convOf(next, key)
                    val appended = appendToMessage(conv, frame.messageId, frame.delta, thought = false)
                    val updated = if (appended.first) {
                        conv.copy(messages = appended.second, sending = true)
                    } else {
                        val stream = if (conv.stream == null || conv.stream.id != frame.messageId) {
                            Streaming(id = frame.messageId, atMs = frame.atMs)
                        } else {
                            conv.stream
                        }
                        conv.copy(
                            sending = true,
                            stream = stream.copy(text = stream.text + frame.delta, thoughtDone = true)
                        )
                    }
                    next = withConv(next, key, updated)
                    next = upsertActivityRunning(next, source, frame.cid, frame.atMs)
                }
                SERVER_THOUGHT_DELTA -> {
                    val conv = convOf(next, key)
                    val appended = appendToMessage(conv, frame.messageId, frame.delta, thought = true)
                    val updated = if (appended.first) {
                        conv.copy(messages = appended.second, sending = true)
                    } else {
                        val stream = when {
                            conv.stream == null -> Streaming(id = frame.messageId, atMs = frame.atMs)
                            conv.stream.id != frame.messageId -> conv.stream.copy(id = frame.messageId)
                            else -> conv.stream
                        }
                        conv.copy(
                            sending = true,
                            stream = stream.copy(thought = stream.thought + frame.delta, thoughtDone = false)
                        )
                    }
                    next = withConv(next, key, updated)
                    next = upsertActivityRunning(next, source, frame.cid, frame.atMs)
                }
                SERVER_TOOL_CALL, SERVER_DIFF -> {
                    val message = frame.message
                    if (message != null) {
                        val conv = flushStream(convOf(next, key))
                        val replaced = replaceMessage(conv, message)
                        val updated = if (replaced.first) {
                            conv.copy(messages = replaced.second)
                        } else {
                            conv.copy(messages = conv.messages + message, sending = true)
                        }
                        next = withConv(next, key, updated)
                        // A non-terminal tool call is live work (v1.4.1):
                        // light the home "进行中" count from the stream.
                        val status = message.tool?.status?.lowercase().orEmpty()
                        if (status !in TERMINAL_TOOL_STATUSES) {
                            next = upsertActivityRunning(next, source, frame.cid, frame.atMs)
                        }
                    }
                }
                SERVER_PERMISSION_REQUEST -> {
                    val permission = frame.permission
                    if (permission != null) {
                        val filled = permission.copy(
                            source = permission.source.ifEmpty { frame.source },
                            sessionId = permission.sessionId.ifEmpty { frame.cid }
                        )
                        val updatedActivity = next.activity?.let { act ->
                            val item = PendingPermissionItem(
                                source = filled.source,
                                cid = filled.sessionId,
                                sessionTitle = sessionTitleLocked(next, filled.source, filled.sessionId),
                                request = filled
                            )
                            act.copy(
                                permissions = act.permissions.filterNot { it.request.id == filled.id } + item
                            )
                        }
                        next = next.copy(
                            perms = next.perms + (filled.id to filled),
                            activity = updatedActivity
                        )
                        next = markPending(next, filled.sessionId)
                    }
                }
                SERVER_PERMISSION_RESOLVED -> {
                    val rid = frameRequestId(frame)
                    val cid = next.perms[rid]?.sessionId
                        ?: next.activity?.permissions?.firstOrNull { it.request.id == rid }?.cid
                        ?: frame.cid
                    val updatedActivity = next.activity?.let { act ->
                        act.copy(permissions = act.permissions.filterNot { it.request.id == rid })
                    }
                    next = next.copy(
                        perms = next.perms - rid,
                        pendingSubmitting = next.pendingSubmitting - rid,
                        activity = updatedActivity
                    )
                    next = clearPending(next, cid)
                }
                SERVER_QUESTION -> {
                    val question = frame.question
                    if (question != null) {
                        val filled = question.copy(
                            source = question.source.ifEmpty { frame.source },
                            sessionId = question.sessionId.ifEmpty { frame.cid }
                        )
                        val updatedActivity = next.activity?.let { act ->
                            val item = PendingQuestionItem(
                                source = filled.source,
                                cid = filled.sessionId,
                                sessionTitle = sessionTitleLocked(next, filled.source, filled.sessionId),
                                question = filled
                            )
                            act.copy(
                                questions = act.questions.filterNot { it.question.id == filled.id } + item
                            )
                        }
                        next = next.copy(
                            quests = next.quests + (filled.id to filled),
                            activity = updatedActivity
                        )
                        next = markPending(next, filled.sessionId)
                    }
                }
                SERVER_QUESTION_RESOLVED -> {
                    val rid = frameRequestId(frame)
                    val cid = next.quests[rid]?.sessionId
                        ?: next.activity?.questions?.firstOrNull { it.question.id == rid }?.cid
                        ?: frame.cid
                    val updatedActivity = next.activity?.let { act ->
                        act.copy(questions = act.questions.filterNot { it.question.id == rid })
                    }
                    next = next.copy(
                        quests = next.quests - rid,
                        pendingSubmitting = next.pendingSubmitting - rid,
                        activity = updatedActivity
                    )
                    next = clearPending(next, cid)
                }
                SERVER_PENDING_SNAPSHOT -> {
                    // Authoritative card set for this conversation (A07):
                    // drop every local card it does not list.
                    val stalePerms = next.perms.values
                        .filter { it.sessionId == frame.cid && (it.source.isEmpty() || it.source == frame.source) }
                        .map { it.id }.toSet()
                    val staleQuests = next.quests.values
                        .filter { it.sessionId == frame.cid && (it.source.isEmpty() || it.source == frame.source) }
                        .map { it.id }.toSet()
                    next = next.copy(perms = next.perms - stalePerms, quests = next.quests - staleQuests)
                    val snapPerms = mutableListOf<PendingPermissionItem>()
                    val title = sessionTitleLocked(next, frame.source, frame.cid)
                    for (p in frame.permissions) {
                        val filled = p.copy(
                            source = p.source.ifEmpty { frame.source },
                            sessionId = p.sessionId.ifEmpty { frame.cid }
                        )
                        next = next.copy(perms = next.perms + (filled.id to filled))
                        snapPerms += PendingPermissionItem(
                            source = filled.source,
                            cid = filled.sessionId,
                            sessionTitle = title,
                            request = filled
                        )
                    }
                    val snapQuests = mutableListOf<PendingQuestionItem>()
                    for (q in frame.questions) {
                        val filled = q.copy(
                            source = q.source.ifEmpty { frame.source },
                            sessionId = q.sessionId.ifEmpty { frame.cid }
                        )
                        next = next.copy(quests = next.quests + (filled.id to filled))
                        snapQuests += PendingQuestionItem(
                            source = filled.source,
                            cid = filled.sessionId,
                            sessionTitle = title,
                            question = filled
                        )
                    }
                    next.activity?.let { act ->
                        val keepPerms = act.permissions.filterNot {
                            it.cid == frame.cid && (it.source.isEmpty() || it.source == frame.source)
                        }
                        val keepQuests = act.questions.filterNot {
                            it.cid == frame.cid && (it.source.isEmpty() || it.source == frame.source)
                        }
                        next = next.copy(
                            activity = act.copy(
                                permissions = keepPerms + snapPerms,
                                questions = keepQuests + snapQuests
                            )
                        )
                    }
                    val liveIds = next.perms.keys + next.quests.keys
                    next = next.copy(pendingSubmitting = next.pendingSubmitting.intersect(liveIds))
                    next = if (frame.permissions.isEmpty() && frame.questions.isEmpty()) {
                        clearPending(next, frame.cid)
                    } else {
                        markPending(next, frame.cid)
                    }
                }
                SERVER_PROMPT_ACK -> {
                    // Acceptance receipt only (A06): handled by the
                    // controller's pending-send bookkeeping; the store
                    // just retires the echo's unconfirmed mark. The turn
                    // is accepted work, so it also lights the running
                    // count immediately (v1.4.1).
                    next = upsertActivityRunning(next, source, frame.cid, frame.atMs)
                    if (frame.clientMessageId.isNotEmpty()) {
                        val conv = convOf(next, key)
                        if (frame.clientMessageId in conv.unconfirmedEchoIds) {
                            next = withConv(
                                next, key,
                                conv.copy(unconfirmedEchoIds = conv.unconfirmedEchoIds - frame.clientMessageId)
                            )
                        }
                    }
                }
                SERVER_TURN_DONE -> {
                    val conv = flushStream(convOf(next, key))
                    // Round-3 fix: a dispatching card restored from a
                    // snapshot settles when its turn completes — the
                    // completion cleared frame is the primary signal, and
                    // turn_done matching its clientMessageId is the belt
                    // (a queued turn is the only bridge turn that can be
                    // dispatching, so an unstamped turn_done retires it
                    // too). Exactly that card goes; other queued items stay.
                    val settled = conv.queuedSends.filterNot { entry ->
                        entry.dispatching &&
                            (frame.clientMessageId.isEmpty() ||
                                entry.clientMessageId == frame.clientMessageId)
                    }
                    val updated = conv.copy(
                        sending = false, queued = 0, queuedSends = settled
                    )
                    next = withConv(next, key, updated)
                    next.activity?.let { act ->
                        val trimmedRunning = act.running.filterNot { it.source == source.wire && it.cid == frame.cid }
                        if (trimmedRunning.size != act.running.size) {
                            next = next.copy(activity = act.copy(running = trimmedRunning))
                        }
                    }
                    if (frame.stopReason != "cancelled" && updated.messages.isNotEmpty() &&
                        updated.messages.last().role == Role.Assistant
                    ) {
                        val at = if (frame.atMs > 0) frame.atMs else System.currentTimeMillis()
                        next = markAssistantReplied(next, source, frame.cid, at)
                    }
                }
                SERVER_SESSION_CONFIG -> {
                    // Fresh config axes from the bridge (v1.4.1): warm-up
                    // landing after the chat opened, or a live change.
                    // Merged into what the input island already shows so a
                    // partial config can never blank a known axis.
                    val incoming = frame.config
                    if (incoming != null) {
                        val conv = convOf(next, key)
                        val merged = mergeSessionConfig(conv.config, incoming)
                        if (merged != conv.config) {
                            next = withConv(next, key, conv.copy(config = merged))
                        }
                    }
                }
                SERVER_STEPS_UPDATE -> {
                    // The desktop turn's checklist moved (update_steps /
                    // plan). The frame carries the whole newest list, and
                    // only a non-empty one is applied: null and [] both mean
                    // "nothing to say" (the bridge tags the field
                    // `omitempty`), so the bar keeps what it shows. There is
                    // no clear frame by design.
                    val steps = frame.steps
                    if (!steps.isNullOrEmpty()) {
                        next = withConv(next, key, convOf(next, key).copy(steps = steps))
                    }
                }
                SERVER_HISTORY_SYNC -> {
                    // Desktop-side increment: fold it in without touching the
                    // scroll anchor (the chat page decides about the tail),
                    // and stamp the session row so the unread dot and the
                    // sort follow the newest reply.
                    val conv = convOf(next, key)
                    // A history_sync may also carry the checklist. Only a
                    // non-empty list updates it — absent and [] keep what the
                    // phone already shows (no clear semantics on the wire).
                    val merged = mergeMessagesInto(conv, frame.messages)
                    val carriedSteps = frame.steps
                    next = withConv(
                        next, key,
                        if (!carriedSteps.isNullOrEmpty()) merged.copy(steps = carriedSteps) else merged
                    )
                    val assistantAt = when {
                        frame.lastAssistantAt > 0 -> frame.lastAssistantAt
                        else -> frame.messages
                            .filter { it.role == Role.Assistant && it.atMs > 0 }
                            .maxOfOrNull { it.atMs } ?: 0L
                    }
                    val updatedMs = when {
                        frame.updatedMs > 0 -> frame.updatedMs
                        frame.messages.isNotEmpty() -> frame.messages.maxOfOrNull { it.atMs } ?: frame.atMs
                        else -> frame.atMs
                    }
                    next = markSessionTouched(next, source, frame.cid, assistantAt, updatedMs)
                }
                SERVER_SESSIONS_DIRTY -> {
                    // List-level nudge: re-sort and re-light the dot. An
                    // unknown cid creates no row here; the controller notices
                    // and pulls the real list.
                    next = markSessionTouched(
                        next, source, frame.cid, frame.lastAssistantAt,
                        if (frame.updatedMs > 0) frame.updatedMs else frame.atMs
                    )
                }
                SERVER_EXTERNAL_BUSY -> {
                    // Anti-collision rollback: the send never ran. Drop the
                    // optimistic local echo of that exact text, stop the
                    // sending tint and the optimistic steer count, and park
                    // the draft for the "still send" card. The controller
                    // restores draft text and attachments on top of this.
                    val conv = convOf(next, key)
                    var updated = conv.copy(
                        externalBusyText = frame.text,
                        externalBusyMsg = frame.error.ifEmpty { "电脑端刚刚有新输出，已同步最新回复" },
                        sending = false,
                        queued = maxOf(0, conv.queued - 1)
                    )
                    val echoIdx = if (frame.clientMessageId.isNotEmpty()) {
                        updated.messages.indexOfLast { it.id == "local:${frame.clientMessageId}" }
                    } else if (frame.text.isNotEmpty()) {
                        updated.messages.indexOfLast {
                            it.id.startsWith("local:") && it.role == Role.User && it.text == frame.text
                        }
                    } else {
                        -1
                    }
                    if (echoIdx >= 0) {
                        val removedId = updated.messages[echoIdx].id.removePrefix("local:")
                        updated = updated.copy(
                            messages = updated.messages.filterIndexed { i, _ -> i != echoIdx },
                            unconfirmedEchoIds = updated.unconfirmedEchoIds - removedId -
                                frame.clientMessageId
                        )
                    }
                    next = withConv(next, key, updated)
                }
                SERVER_DESKTOP_BUSY_QUEUED -> {
                    // 2A queue: the desktop app is still working on this
                    // session, so the prompt was NOT sent — it waits on the
                    // bridge. Pull the optimistic echo (it is not history),
                    // stop the sending tint so the button never fake-dead
                    // ends, and keep text+images in the queue entry so a
                    // cancel can hand them straight back to the composer.
                    val queueId = frame.queueId.ifEmpty { frame.clientMessageId }
                    val nothingToHold = queueId.isEmpty() && frame.text.isEmpty() &&
                        frame.images.isEmpty()
                    // Epoch prelude first (committed even if this frame
                    // then turns out stale): a new incarnation demotes
                    // everything held from the dead one to needs-confirm.
                    val convNow = queueEpochPrelude(convOf(next, key), frame.queueEpoch)
                    val baseNext = withConv(next, key, convNow)
                    val existingItem = convNow.queuedSends.firstOrNull { it.queueId == queueId }
                    val retiredAt = convNow.retiredQueueVersions[queueId] ?: 0L
                    next = when {
                        nothingToHold ->
                            // Nothing to name the entry by: still stop the tint.
                            withConv(baseNext, key, convNow.copy(sending = false))
                        frame.queueVersion > 0 && retiredAt >= frame.queueVersion ->
                            // A cleared verdict for this id already landed
                            // at a newer version: never resurrect it.
                            baseNext
                        existingItem != null && frame.queueVersion > 0 &&
                            frame.queueVersion < existingItem.queueVersion ->
                            // Stale revision of THIS item (other items'
                            // older events still land — per-item gate).
                            baseNext
                        else -> enqueueLocked(
                            baseNext, source, frame.cid,
                            QueuedSend(
                                queueId = queueId,
                                clientMessageId = frame.clientMessageId,
                                text = frame.text,
                                images = frame.images,
                                reason = frame.reason,
                                atMs = frame.atMs,
                                queueVersion = frame.queueVersion
                            ),
                            queueVersion = frame.queueVersion
                        )
                    }
                }
                SERVER_DESKTOP_QUEUE_CLEARED -> {
                    // Dispatched, canceled or timed out: the entry goes.
                    // Nothing else moves here — a dispatched message shows
                    // up as a normal turn through prompt_ack/text_delta.
                    // The controller's post-frame hook reads the pre-frame
                    // snapshot for draft restore / force replacement.
                    val conv = queueEpochPrelude(convOf(next, key), frame.queueEpoch)
                    val qid = frame.queueId
                    val matched = conv.queuedSends.firstOrNull { entry ->
                        (qid.isNotEmpty() && entry.queueId == qid) ||
                            (qid.isEmpty() && frame.clientMessageId.isNotEmpty() &&
                                entry.clientMessageId == frame.clientMessageId)
                    }
                    val staleForItem = matched != null && frame.queueVersion > 0 &&
                        frame.queueVersion < matched.queueVersion
                    if (staleForItem) {
                        next = withConv(next, key, conv)
                    } else {
                        val keep = conv.queuedSends.filterNot { entry ->
                            (qid.isNotEmpty() && entry.queueId == qid) ||
                                (qid.isEmpty() && frame.clientMessageId.isNotEmpty() &&
                                    entry.clientMessageId == frame.clientMessageId)
                        }
                        val retired = conv.retiredQueueVersions.toMutableMap()
                        if (frame.queueVersion > 0) {
                            val removedIds = conv.queuedSends
                                .filter { it !in keep }
                                .map { it.queueId }
                            for (rid in removedIds + listOf(qid).filter { it.isNotEmpty() }) {
                                retired[rid] = maxOf(retired[rid] ?: 0L, frame.queueVersion)
                            }
                        }
                        next = withConv(
                            next, key,
                            conv.copy(
                                queuedSends = keep,
                                retiredQueueVersions = retired,
                                queueVersion = maxOf(conv.queueVersion, frame.queueVersion)
                            )
                        )
                    }
                }
                SERVER_QUEUE_CANCEL_RESULT -> {
                    // Review fix 2: the targeted cancel verdict. Canceled
                    // and already_started both retire the card here (the
                    // controller decides restore/resend from its pre-frame
                    // snapshot + intent); not_found keeps the content as
                    // needs-confirm instead of guessing.
                    val conv = queueEpochPrelude(convOf(next, key), frame.queueEpoch)
                    val qid = frame.queueId
                    val matched = conv.queuedSends.firstOrNull { entry ->
                        (qid.isNotEmpty() && entry.queueId == qid) ||
                            (qid.isEmpty() && frame.clientMessageId.isNotEmpty() &&
                                entry.clientMessageId == frame.clientMessageId)
                    }
                    val staleForItem = matched != null && frame.queueVersion > 0 &&
                        frame.queueVersion < matched.queueVersion
                    if (staleForItem) {
                        next = withConv(next, key, conv)
                    } else {
                        // Legacy epoch-less v0 verdict resets the counter
                        // (restarted bridge numbering restarts at 1);
                        // epochChanged already reset it in the prelude.
                        val newVersion = if (frame.queueVersion == 0L && frame.queueEpoch.isEmpty()) 0L
                            else maxOf(conv.queueVersion, frame.queueVersion)
                        val retired = conv.retiredQueueVersions.toMutableMap()
                        val updated = when (frame.reason) {
                            "canceled", "already_started", "timeout" -> {
                                if (frame.queueVersion > 0 && qid.isNotEmpty()) {
                                    retired[qid] = maxOf(retired[qid] ?: 0L, frame.queueVersion)
                                }
                                conv.queuedSends.filterNot { entry ->
                                    (qid.isNotEmpty() && entry.queueId == qid) ||
                                        (qid.isEmpty() && frame.clientMessageId.isNotEmpty() &&
                                            entry.clientMessageId == frame.clientMessageId)
                                }
                            }
                            "not_found" -> conv.queuedSends.map { entry ->
                                if (qid.isNotEmpty() && entry.queueId == qid) {
                                    entry.copy(
                                        needsConfirm = true,
                                        withdrawing = false,
                                        forceAfterCancel = false,
                                        queueVersion = maxOf(entry.queueVersion, frame.queueVersion)
                                    )
                                } else entry
                            }
                            else -> conv.queuedSends
                        }
                        next = withConv(
                            next, key,
                            conv.copy(
                                queuedSends = updated,
                                retiredQueueVersions = retired,
                                queueVersion = newVersion
                            )
                        )
                    }
                }
                SERVER_QUEUE_SNAPSHOT -> {
                    // Review fix 3: authoritative held set. Newer (or equal)
                    // version replaces the server-known items by queueId;
                    // local-only items demote only when they were restored
                    // from persistence (server restarted / queue lost) and
                    // are kept as needs-confirm instead of vanishing.
                    // Live items absent from the snapshot simply retire.
                    val convPre = convOf(next, key)
                    val epochChanged = epochChangedFrom(convPre, frame.queueEpoch)
                    val sameEpoch = frame.queueEpoch.isNotEmpty() &&
                        frame.queueEpoch == convPre.queueEpoch
                    val staleSameEpoch = sameEpoch && frame.queueVersion > 0 &&
                        frame.queueVersion < convPre.queueVersion
                    if (!staleSameEpoch) {
                        // Epoch-less frames (older bridges / legacy resets):
                        // a v0 or lower-version snapshot can only be a
                        // restarted bridge whose numbering restarted —
                        // treat it as an incarnation reset, never as a
                        // stale snapshot to skip (that would lose the new
                        // incarnation's queue forever). Versioned frames
                        // from a real bridge always carry the epoch, and
                        // same-epoch staleness is handled above.
                        val legacyReset = frame.queueEpoch.isEmpty() &&
                            (frame.queueVersion == 0L || frame.queueVersion < convPre.queueVersion)
                        val reset = epochChanged || legacyReset
                        val base = when {
                            epochChanged -> queueEpochPrelude(convPre, frame.queueEpoch)
                            legacyReset -> convPre.copy(
                                queueVersion = 0,
                                retiredQueueVersions = emptyMap(),
                                queuedSends = convPre.queuedSends.map {
                                    it.copy(needsConfirm = true, dispatching = false)
                                }
                            )
                            else -> queueEpochPrelude(convPre, frame.queueEpoch)
                        }
                        val incoming = frame.queued.map { qi ->
                            QueuedSend(
                                queueId = qi.queueId,
                                clientMessageId = qi.clientMessageId,
                                text = qi.text,
                                images = qi.images,
                                reason = qi.reason,
                                atMs = qi.atMs,
                                dispatching = qi.state == "dispatching",
                                queueVersion = frame.queueVersion
                            )
                        }
                        val localById = base.queuedSends.associateBy { it.queueId }
                        val merged = incoming.map { inc ->
                            val local = localById[inc.queueId]
                            if (local == null) {
                                inc
                            } else {
                                // Present in the authoritative set: the
                                // bridge provably holds it, so any earlier
                                // needs-confirm doubt is resolved.
                                inc.copy(
                                    withdrawing = local.withdrawing,
                                    forceAfterCancel = local.forceAfterCancel,
                                    restored = local.restored
                                )
                            }
                        }
                        val incomingIds = incoming.map { it.queueId }.toSet()
                        val orphaned = base.queuedSends.filter {
                            it.queueId !in incomingIds && !it.dispatching
                        }.mapNotNull {
                            when {
                                // Incarnation change/reset: absence proves
                                // nothing about execution — keep every
                                // orphan as needs-confirm (live or restored,
                                // phone restarted or not). Withdraw intent
                                // survives for the post-snapshot retry.
                                reset -> it.copy(needsConfirm = true)
                                // Round-3 fix: an already unresolved item is
                                // user content awaiting a decision. It
                                // survives EVERY later snapshot (reconnect,
                                // gap repair, epoch-stable replays) until
                                // the user acts or a verifiable verdict
                                // (cancel result / cleared frame) retires it
                                // — absence from a snapshot alone must never
                                // silently delete it on the second reconnect.
                                it.needsConfirm -> it
                                it.restored -> it.copy(needsConfirm = true)
                                // Same incarnation, authoritative snapshot
                                // at/after the item's version: it retired
                                // while away and the snapshot proves it.
                                else -> null
                            }
                        }
                        val retired = base.retiredQueueVersions
                            .filterValues { it > frame.queueVersion }
                        next = withConv(
                            next, key,
                            base.copy(
                                queuedSends = merged + orphaned,
                                retiredQueueVersions = retired,
                                queueVersion = if (reset) frame.queueVersion
                                    else maxOf(base.queueVersion, frame.queueVersion),
                                queueEpoch = frame.queueEpoch.ifEmpty { convPre.queueEpoch }
                            )
                        )
                    }
                }
                SERVER_ERROR -> {
                    var conv = convOf(next, key)
                    if (frame.clientMessageId.isNotEmpty()) {
                        // Host rejected this exact send (A06): its echo
                        // goes away with the error instead of orphaning.
                        conv = conv.copy(
                            messages = conv.messages.filterNot {
                                it.id == "local:${frame.clientMessageId}"
                            },
                            unconfirmedEchoIds = conv.unconfirmedEchoIds - frame.clientMessageId
                        )
                    }
                    next = withConv(next, key, conv.copy(err = frame.error, sending = false))
                }
                SERVER_MONITOR_TICK -> {
                    val monitor = frame.monitor
                    if (monitor != null) {
                        next = next.copy(
                            monitors = if (frame.cid.isNotEmpty()) {
                                next.monitors + (ConvKey(source, frame.cid) to monitor)
                            } else {
                                next.monitors
                            }
                        )
                    }
                }
            }
            if (frame.atMs > 0) next = next.copy(lastTick = frame.atMs)
            next
        }
    }

    private fun flushStream(conv: ConversationState): ConversationState {
        val stream = conv.stream ?: return conv.copy(stream = null)
        if (stream.text.isEmpty() && stream.thought.isEmpty()) return conv.copy(stream = null)
        val message = if (stream.text.isEmpty()) {
            Message(id = stream.id, role = Role.Thought, text = stream.thought, atMs = stream.atMs)
        } else {
            Message(id = stream.id, role = Role.Assistant, text = stream.text, atMs = stream.atMs)
        }
        return conv.copy(messages = conv.messages + message, stream = null)
    }

    private fun appendToMessage(
        conv: ConversationState,
        id: String,
        delta: String,
        thought: Boolean
    ): Pair<Boolean, List<Message>> {
        if (id.isEmpty() || delta.isEmpty()) return false to conv.messages
        val index = conv.messages.indexOfFirst { it.id == id }
        if (index < 0) return false to conv.messages
        val next = conv.messages.toMutableList()
        val entry = next[index]
        next[index] = if (thought) {
            entry.copy(thought = entry.thought + delta)
        } else {
            entry.copy(role = Role.Assistant, text = entry.text + delta)
        }
        return true to next
    }

    private fun replaceMessage(conv: ConversationState, message: Message): Pair<Boolean, List<Message>> {
        if (message.id.isEmpty()) return false to conv.messages
        val index = conv.messages.indexOfFirst { it.id == message.id }
        if (index < 0) return false to conv.messages
        val next = conv.messages.toMutableList()
        next[index] = message
        return true to next
    }

    private fun frameRequestId(frame: ServerFrame): String = when {
        !frame.permission?.id.isNullOrEmpty() -> frame.permission.id
        !frame.question?.id.isNullOrEmpty() -> frame.question.id
        else -> frame.messageId
    }

    private fun hasPendingLocked(state: StoreState, cid: String): Boolean =
        state.perms.values.any { it.sessionId == cid } || state.quests.values.any { it.sessionId == cid }

    /**
     * Adds one session to the activity snapshot's running list when a
     * live frame proves work is happening on it (v1.4.1, fix 7.1): the
     * home badges must turn "N 个进行中" on from the stream itself, not
     * only from the next activity poll. No-op without a snapshot (the
     * first poll establishes it) or when the session is already listed.
     * turn_done is the only removal, as before.
     */
    private fun upsertActivityRunning(
        state: StoreState, source: Source, cid: String, atMs: Long
    ): StoreState {
        if (cid.isEmpty()) return state
        val act = state.activity ?: return state
        if (act.running.any { it.cid == cid && sourceMatches(it.source, source) }) return state
        val item = RunningSessionItem(
            source = source.wire,
            cid = cid,
            title = sessionTitleLocked(state, source.wire, cid),
            startedMs = if (atMs > 0) atMs else System.currentTimeMillis()
        )
        return state.copy(activity = act.copy(running = act.running + item))
    }

    private fun markPending(state: StoreState, cid: String): StoreState {
        if (cid.isEmpty()) return state
        val sessions = state.sessions.mapValues { (_, rows) ->
            rows.map { if (it.cid == cid) it.copy(pending = true) else it }
        }
        return state.copy(sessions = sessions, generation = state.generation + 1)
    }

    private fun clearPending(state: StoreState, cid: String): StoreState {
        if (cid.isEmpty() || hasPendingLocked(state, cid)) return state
        val sessions = state.sessions.mapValues { (_, rows) ->
            rows.map { if (it.cid == cid) it.copy(pending = false) else it }
        }
        return state.copy(sessions = sessions)
    }

    private fun markAssistantReplied(state: StoreState, src: Source, cid: String, atMs: Long): StoreState =
        markSessionTouched(state, src, cid, atMs, atMs)

    /** Advances one session row's reply/update stamps (never backwards). */
    private fun markSessionTouched(
        state: StoreState, src: Source, cid: String, assistantAtMs: Long, updatedMs: Long
    ): StoreState {
        if (cid.isEmpty()) return state
        val rows = state.sessions[src] ?: return state
        var changed = false
        val nextRows = rows.map { row ->
            if (row.cid != cid) {
                row
            } else {
                val updated = row.copy(
                    lastAssistantAt = maxOf(row.lastAssistantAt, assistantAtMs),
                    updatedMs = maxOf(row.updatedMs, updatedMs)
                )
                if (updated != row) changed = true
                updated
            }
        }
        return if (changed) {
            state.copy(sessions = state.sessions + (src to nextRows), generation = state.generation + 1)
        } else {
            state
        }
    }

    private fun sourceOfLocked(state: StoreState, cid: String): Source {
        if (cid.isNotEmpty()) {
            state.convs.keys.firstOrNull { it.cid == cid }?.let { return it.source }
            for ((src, rows) in state.sessions) {
                if (rows.any { it.cid == cid }) return src
            }
        }
        return state.source
    }

    private fun sessionTitleLocked(state: StoreState, srcWire: String, cid: String): String {
        if (cid.isEmpty()) return ""
        val preferred = Source.fromWire(srcWire)
        if (preferred != null) {
            state.sessions[preferred]?.firstOrNull { it.cid == cid }?.title
                ?.takeIf { it.isNotBlank() }?.let { return it }
            state.convs[ConvKey(preferred, cid)]?.title
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        for ((_, rows) in state.sessions) {
            rows.firstOrNull { it.cid == cid }?.title?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return state.convs.entries.firstOrNull { it.key.cid == cid }?.value?.title.orEmpty()
    }

    // -- Queries the pages ask every frame (cheap, snapshot-based). --------

    fun pendingCards(src: Source, cid: String): List<PendingCard> {
        val state = current()
        val cards = mutableListOf<PendingCard>()
        for (permission in state.perms.values) {
            if (permission.sessionId == cid && sourceMatches(permission.source, src)) {
                cards += PendingCard.PermissionCard(permission)
            }
        }
        for (question in state.quests.values) {
            if (question.sessionId == cid && sourceMatches(question.source, src)) {
                cards += PendingCard.QuestionCard(question)
            }
        }
        return cards.sortedBy { it.atMs }
    }

    fun pendingCountFor(src: Source, cid: String): Int = pendingCards(src, cid).size

    fun pendingAnywhere(): Int = current().let { it.perms.size + it.quests.size }

    fun pendingLabel(src: Source, cid: String): String {
        val state = current()
        if (state.perms.values.any { it.sessionId == cid && sourceMatches(it.source, src) }) {
            return "待审批"
        }
        if (state.quests.values.any { it.sessionId == cid && sourceMatches(it.source, src) }) {
            return "待回答"
        }
        return ""
    }

    fun sourceAvailable(src: Source): Pair<Boolean, String> {
        for (info in current().sources) {
            if (info.source == src.wire) return info.available to info.unavailable
        }
        return true to ""
    }
}

/** Rows that need the user first, newest first within each group (stable). */
fun sortSessions(rows: List<SessionSummary>): List<SessionSummary> =
    rows.sortedWith(compareByDescending<SessionSummary> { it.pending }.thenByDescending { it.updatedMs })

/** Keeps rows whose title or cwd contains the query, ignoring case. */
fun filterSessions(rows: List<SessionSummary>, query: String): List<SessionSummary> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return rows
    return rows.filter {
        it.title.lowercase().contains(q) || it.cwd.lowercase().contains(q)
    }
}

/**
 * Phase 10 (10.5.3): whether scrolling near the oldest row should silently
 * fetch the previous page. The chat is a reverse LazyColumn, so index 0 is
 * the newest row and [maxVisibleIndex] (the largest visible index, i.e. the
 * visually topmost row) grows towards the oldest one.
 *
 * The fetch fires inside a [threshold]-item buffer below the top, never
 * while a page is already in flight, and never after a failure (the retry
 * pill owns that case, so a broken line cannot spin). An empty list and a
 * complete timeline never fetch.
 */
fun shouldAutoLoadOlder(
    partial: Boolean,
    loadingOlder: Boolean,
    hasError: Boolean,
    totalItems: Int,
    maxVisibleIndex: Int,
    threshold: Int = 6
): Boolean {
    if (!partial || loadingOlder || hasError) return false
    if (totalItems <= 0 || maxVisibleIndex < 0) return false
    val remaining = totalItems - 1 - maxVisibleIndex
    return remaining <= threshold
}

/** The three time buckets behind the home's 今天 / 昨天 / 更早 filter. */
enum class TodayWindow { Today, Yesterday, Earlier }

fun todayWindowLabel(window: TodayWindow): String = when (window) {
    TodayWindow.Today -> "今天"
    TodayWindow.Yesterday -> "昨天"
    TodayWindow.Earlier -> "更早"
}

/**
 * Buckets one session's [updatedMs] against the bridge's clock (phase 10,
 * 10.3). The bridge's [serverNowMs] is what counts, never the phone's own
 * clock: a phone in another timezone would otherwise shift "today".
 *
 * A non-positive clock (an old bridge, or a row with no stamp) reads as
 * Today — the inbox shows such a row rather than hiding it.
 */
fun todayWindowOf(
    updatedMs: Long,
    serverNowMs: Long,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault()
): TodayWindow {
    if (serverNowMs <= 0 || updatedMs <= 0) return TodayWindow.Today
    val today = java.time.Instant.ofEpochMilli(serverNowMs).atZone(zone).toLocalDate()
    val day = java.time.Instant.ofEpochMilli(updatedMs).atZone(zone).toLocalDate()
    return when {
        day.isAfter(today) -> TodayWindow.Today
        day.isEqual(today) -> TodayWindow.Today
        day.isEqual(today.minusDays(1)) -> TodayWindow.Yesterday
        else -> TodayWindow.Earlier
    }
}
