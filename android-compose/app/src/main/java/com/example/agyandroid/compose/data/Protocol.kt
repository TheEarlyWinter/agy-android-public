package com.example.agyandroid.compose.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// 1:1 mapping of shared/protocol (protocol.go). Field names, the empty-value
// omissions and the snake_case cursor fields stay wire-identical so the
// host bridge needs no change. Unknown keys are ignored, as the Go client
// does, so a bridge newer than this build still parses.
val BridgeJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

/**
 * Phase 11 (v1.3.1): the timeline_version a host reports when its Seq
 * numbering comes from the deterministic transcript-file reader. Any other
 * value (0 = pre-v1.3.1 bridge or the session/load fallback, 1 = the older
 * ACP-based numbering) means the numbers on the wire are NOT guaranteed to
 * line up with what this cache already holds.
 */
const val TIMELINE_VERSION_TRANSCRIPT = 2

@Serializable
enum class Source {
    @SerialName("desktop") Desktop;

    val wire: String get() = "desktop"

    companion object {
        fun fromWire(value: String): Source? = when (value) {
            "desktop" -> Desktop
            else -> null
        }

        fun isValid(value: String): Boolean = fromWire(value) != null
    }
}

/**
 * Whether a wire source string carried by a card or a running row names
 * [expected].
 *
 * An empty string means "the host did not say", which every source matches
 * (older bridges omit it). Otherwise the comparison goes through
 * [Source.fromWire] rather than comparing the raw string with `wire`, so a
 * spelling change cannot silently stop matching while the rest of the app
 * still decodes the frame.
 */
fun sourceMatches(itemSource: String, expected: Source): Boolean =
    itemSource.isEmpty() || Source.fromWire(itemSource) == expected

@Serializable
enum class Role {
    @SerialName("user") User,
    @SerialName("assistant") Assistant,
    @SerialName("thought") Thought,
    @SerialName("tool") Tool,
    @SerialName("system") System
}

@Serializable
data class ToolCall(
    val id: String = "",
    val title: String = "",
    val kind: String = "",
    val status: String = "",
    val command: String = "",
    val path: String = "",
    val output: String = "",
    val atMs: Long = 0
)

@Serializable
data class Diff(
    val path: String = "",
    val oldText: String = "",
    val newText: String = "",
    val atMs: Long = 0,
    val truncated: Boolean = false
)

@Serializable
data class Message(
    val id: String = "",
    val role: Role = Role.System,
    val text: String = "",
    val thought: String = "",
    val tool: ToolCall? = null,
    val diff: Diff? = null,
    val atMs: Long = 0,
    // Stable 1-based position in the session timeline; the incremental
    // sync cursor (history?since_seq=N returns Seq > N).
    val seq: Long = 0,
    // User-uploaded pictures on a Role.User message: slash paths relative
    // to brain/<cid>/ (".user_uploaded/...") from the bridge, or a local
    // content:// preview on a just-sent optimistic echo until the server
    // copy replaces it. Whole-message LocalCache serialization carries it
    // with no schema change; older frames decode to the empty default.
    val images: List<String> = emptyList(),
    // The sending phone's per-message id, stamped by the bridge on the
    // turn's user message so the optimistic echo merges by identity.
    val clientMessageId: String = ""
)

/**
 * One row of the desktop turn's todo checklist (`update_steps` /
 * `sessionUpdate == "plan"`). Wire-identical to shared/protocol's
 * TodoStep: only `title` and `status` exist, and the status vocabulary is
 * pending / in_progress / done / skipped / failed. The bridge may also
 * normalize `completed` to `done`; anything else unknown renders as
 * pending rather than being dropped (see [todoStepStatus]).
 */
@Serializable
data class TodoStep(
    val title: String = "",
    val status: String = ""
)

/**
 * The status a row is rendered with. Unknown, empty or future vocabulary
 * falls back to "pending": a step the phone cannot classify must never
 * look finished.
 */
fun todoStepStatus(step: TodoStep): String = when (val s = step.status.trim()) {
    "in_progress" -> "in_progress"
    "done", "completed" -> "done"
    "skipped" -> "skipped"
    "failed" -> "failed"
    else -> "pending"
}

@Serializable
data class PermissionOption(
    val optionId: String = "",
    val name: String = "",
    val kind: String = ""
)

@Serializable
data class PermissionRequest(
    val id: String = "",
    val source: String = "",
    val sessionId: String = "",
    val toolName: String = "",
    val title: String = "",
    val command: String = "",
    val paths: List<String> = emptyList(),
    val options: List<PermissionOption> = emptyList(),
    val atMs: Long = 0
)

@Serializable
data class QuestionOption(
    val optionId: String = "",
    val label: String = "",
    val description: String = ""
)

/**
 * One question inside a question card (v1.4.1). A single ask_question call
 * can carry several questions; [Question.items] lists them all, and the
 * top-level [Question] fields mirror the first item so older flows keep
 * rendering exactly one question. Absent on frames from older bridges.
 */
@Serializable
data class QuestionItem(
    val id: String = "",
    val question: String = "",
    val multiSelect: Boolean = false,
    val allowCustom: Boolean = false,
    val options: List<QuestionOption> = emptyList()
)

@Serializable
data class Question(
    val id: String = "",
    val source: String = "",
    val sessionId: String = "",
    val header: String = "",
    val question: String = "",
    val multiSelect: Boolean = false,
    val options: List<QuestionOption> = emptyList(),
    val atMs: Long = 0,
    // Every question of a multi-question ask (v1.4.1). Empty on frames
    // from older bridges, which only ever carried the top-level fields.
    val items: List<QuestionItem> = emptyList(),
    // Whether the first question also accepts a free-form answer beyond
    // its options (the bridge's "Other" row). Per-question values live in
    // [QuestionItem.allowCustom].
    val allowCustom: Boolean = false
)

/**
 * The card's questions as the UI renders them: [items] when the bridge
 * sent them, else the legacy top-level fields folded into one item.
 */
fun Question.itemsOrSingle(): List<QuestionItem> =
    if (items.isNotEmpty()) items
    else listOf(
        QuestionItem(
            id = "0", question = question, multiSelect = multiSelect,
            allowCustom = allowCustom, options = options
        )
    )

@Serializable
data class SessionSummary(
    val cid: String = "",
    val source: String = "",
    val title: String = "",
    val cwd: String = "",
    val updatedMs: Long = 0,
    val pending: Boolean = false,
    @SerialName("last_assistant_at") val lastAssistantAt: Long = 0,
    // v1.5.0 (F5): the phone's own pin / alias / archive. Purely additive —
    // an old bridge simply omits them and every row reads as "normal".
    // `title` always stays the host's title; the UI shows
    // [sessionDisplayTitle] and searches both strings.
    val pinned: Boolean = false,
    val customTitle: String = "",
    val archived: Boolean = false
)

/**
 * Three-state PATCH body for /sessions/{cid}/meta (v1.5.0, F5): a null field
 * is "leave it alone". BridgeJson has explicitNulls = false, so nulls are
 * omitted from the wire and the bridge decodes them back to nil.
 */
@Serializable
data class SessionMetaPatch(
    val pinned: Boolean? = null,
    val customTitle: String? = null,
    val archived: Boolean? = null
)

/** The bridge's answer to a meta PATCH: the session's metadata afterwards. */
@Serializable
data class SessionMeta(
    val pinned: Boolean = false,
    val pinnedAtMs: Long = 0,
    val customTitle: String = "",
    val archived: Boolean = false,
    val updatedAtMs: Long = 0
)

@Serializable
data class ModelOption(
    val id: String = "",
    val name: String = ""
)

@Serializable
data class ConfigOption(
    val id: String = "",
    val name: String = ""
)

@Serializable
data class SessionConfig(
    val model: String = "",
    val thoughtLevel: String = "",
    val mode: String = "",
    val models: List<ModelOption> = emptyList(),
    val thoughtLevels: List<ConfigOption> = emptyList(),
    val modes: List<ConfigOption> = emptyList()
)

const val CLIENT_PROMPT = "prompt"
const val CLIENT_STEER = "steer"
const val CLIENT_CANCEL = "cancel"
const val CLIENT_PERMISSION_REPLY = "permission_reply"
const val CLIENT_QUESTION_REPLY = "question_reply"
const val CLIENT_SUBSCRIBE = "subscribe"
const val CLIENT_UNSUBSCRIBE = "unsubscribe"
// Phase 10 (10.5.2): withdraws one message the bridge is holding because
// the desktop app is still working on that session. Carries source, cid
// and the queueId of the desktop_busy_queued frame that announced it.
const val CLIENT_CANCEL_QUEUED = "cancel_queued"

const val SERVER_TEXT_DELTA = "text_delta"
const val SERVER_THOUGHT_DELTA = "thought_delta"
const val SERVER_TOOL_CALL = "tool_call"
const val SERVER_DIFF = "diff"
const val SERVER_PERMISSION_REQUEST = "permission_request"
const val SERVER_PERMISSION_RESOLVED = "permission_resolved"
const val SERVER_QUESTION = "question"
const val SERVER_QUESTION_RESOLVED = "question_resolved"
const val SERVER_TURN_DONE = "turn_done"
const val SERVER_MONITOR_TICK = "monitor_tick"
const val SERVER_ERROR = "error"
const val SERVER_HELLO = "hello"
const val SERVER_HISTORY_SYNC = "history_sync"
const val SERVER_SESSIONS_DIRTY = "sessions_dirty"
const val SERVER_EXTERNAL_BUSY = "external_busy"
const val SERVER_PROMPT_ACK = "prompt_ack"
const val SERVER_PENDING_SNAPSHOT = "pending_snapshot"
// Phase 10 (10.5.2): the prompt was NOT sent because the desktop app is
// still working on that session; the bridge holds it and dispatches it by
// itself when the desktop settles. `text` echoes the held draft, `queueId`
// identifies it for cancel_queued and for the later cleared frame.
const val SERVER_DESKTOP_BUSY_QUEUED = "desktop_busy_queued"
// Retires one queued message: reason "dispatched" (sent now), "canceled"
// (withdrawn by the phone) or "timeout" (the bridge gave up waiting).
const val SERVER_DESKTOP_QUEUE_CLEARED = "desktop_queue_cleared"
// Review fix 2: targeted answer to one cancel_queued — reason "canceled"
// (withdrawn; draft restore / replacement send permitted),
// "already_started" (dispatcher claimed it; never restore or resend) or
// "not_found" (bridge holds nothing and no retirement record; the item
// becomes needs-confirmation). Absent on older bridges, whose
// desktop_queue_cleared(canceled) broadcast confirms the same way.
const val SERVER_QUEUE_CANCEL_RESULT = "queue_cancel_result"
// Review fix 3: authoritative held-queue set pushed after every
// subscribe, so a restarted phone rebuilds its queue cards. Absent on
// older bridges (the phone keeps only what it still holds locally).
const val SERVER_QUEUE_SNAPSHOT = "queue_snapshot"
// The desktop turn's todo checklist changed (update_steps / plan). Carries
// the whole newest list in `steps`. There is no "cleared" frame: the Go
// side tags the field `omitempty`, so an empty list never reaches the wire.
const val SERVER_STEPS_UPDATE = "steps_update"
// v1.4.1: the bridge learned this session's config axes after the chat was
// already open (cold-start warm-up finishing, or a live config change).
// Carries the axes in `config`; the phone merges, never blanks.
const val SERVER_SESSION_CONFIG = "session_config"

@Serializable
data class ClientFrame(
    val type: String = "",
    val source: String = "",
    val cid: String = "",
    val text: String = "",
    val requestId: String = "",
    val optionId: String = "",
    val allowed: Boolean = false,
    val answers: List<String>? = null,
    // v1.4.1: per-question answers of a multi-question card, keyed by
    // question item id ("q1", …) or index ("0", "1", …). Single-question
    // replies keep using [answers] alone.
    val itemAnswers: Map<String, List<String>>? = null,
    val images: List<String>? = null,
    // Phase 8: skip the anti-collision soft stop after "still send".
    val force: Boolean = false,
    // Per-message id from the sending phone (A06 echo identity).
    val clientMessageId: String = "",
    // Names one queued prompt on cancel_queued (phase 10, 10.5.2).
    val queueId: String = ""
)

@Serializable
data class ServerFrame(
    val type: String = "",
    val source: String = "",
    val cid: String = "",
    val messageId: String = "",
    val delta: String = "",
    val message: Message? = null,
    val permission: PermissionRequest? = null,
    val question: Question? = null,
    val monitor: MonitorStatus? = null,
    val error: String = "",
    val stopReason: String = "",
    val atMs: Long = 0,
    // Phase-8 external-sync fields (absent on older bridge frames).
    val messages: List<Message> = emptyList(),
    val totalSeq: Long = 0,
    val lastAssistantAt: Long = 0,
    val updatedMs: Long = 0,
    val truncated: Boolean = false,
    val text: String = "",
    val clientMessageId: String = "",
    // pending_snapshot authoritative card set (A07).
    val permissions: List<PermissionRequest> = emptyList(),
    val questions: List<Question> = emptyList(),
    // Phase-10 desktop-busy queue fields (absent on older bridges).
    // queueId names the held draft on desktop_busy_queued and the retired
    // one on desktop_queue_cleared; images echoes its attachment ids so a
    // cancel can hand the exact message back to the composer.
    val queueId: String = "",
    val reason: String = "",
    val images: List<String> = emptyList(),
    // Review fix 2/3: per-session queue mutation counter stamped on
    // busy_queued / cleared / cancel_result / snapshot frames. 0 on
    // older-bridge frames (unversioned: always apply).
    val queueVersion: Long = 0,
    // Review fix 3 follow-up: bridge incarnation id for the queue
    // numbering (versions restart at 1 per incarnation). Absent on
    // older bridges; (epoch, version) together order queue events.
    val queueEpoch: String = "",
    // Review fix 3: the authoritative held set on queue_snapshot.
    val queued: List<QueuedItemFrame> = emptyList(),
    // Phase 11 (v1.3.1): which Seq numbering system produced this frame's
    // rows — [TIMELINE_VERSION_TRANSCRIPT] when the host read them straight
    // off the transcript file, 0 when a bridge older than the field (or the
    // session/load fallback) sent the frame. It rides along with every
    // history_sync so the phone can tell "same timeline, keep appending"
    // from "the host renumbered everything, rebuild".
    @SerialName("timeline_version") val timelineVersion: Int = 0,
    // Phase 11 rework (v1.3.1): the host's session file was truncated or
    // rewritten, or the bridge rebuilt its reader, so `messages` is a whole
    // baseline the cache cannot be merged into — not an increment. Absent
    // (false) on every ordinary history_sync, and ignored by older clients.
    @SerialName("stale_baseline") val staleBaseline: Boolean = false,
    // The desktop turn's todo checklist. Only a NON-EMPTY list updates the
    // bar; null (absent) and [] (the Go side never sends it — `omitempty`)
    // both mean "this frame has nothing to say", so the phone keeps what it
    // shows. There is deliberately no clear semantics: a checklist that
    // appeared stays on the conversation until the session is gone.
    val steps: List<TodoStep>? = null,
    // v1.4.1: the session's config axes on a session_config frame. Absent
    // (null) on every other frame and on older bridges.
    val config: SessionConfig? = null
)

/** One held prompt inside a queue_snapshot frame (review fix 3). */
@Serializable
data class QueuedItemFrame(
    val queueId: String = "",
    val clientMessageId: String = "",
    val text: String = "",
    val images: List<String> = emptyList(),
    val reason: String = "",
    val atMs: Long = 0,
    // "queued" (cancellable) or "dispatching" (already claimed).
    val state: String = ""
)

@Serializable
data class PairRequest(
    val code: String = "",
    val deviceName: String = ""
)

@Serializable
data class PairResponse(
    val deviceId: String = "",
    val deviceSecret: String = ""
)

@Serializable
data class SourceInfo(
    val source: String = "",
    val available: Boolean = true,
    val unavailable: String = ""
)

@Serializable
data class Meta(
    val sources: List<SourceInfo> = emptyList(),
    val defaultModel: String = "",
    val appName: String = "",
    val hostname: String = "",
    val protocolMajor: Int = 0,
    val models: List<ModelOption> = emptyList(),
    val thoughtLevels: List<ConfigOption> = emptyList(),
    val modes: List<ConfigOption> = emptyList(),
    // v1.5.0 (F2): where the host would start a new session on its own, and
    // the folders it has worked in lately (newest first). Both are absent
    // on a 1.4.x bridge, so the new-session sheet falls back to the
    // directories carried by the session cache.
    val defaultCwd: String = "",
    val recentCwds: List<String> = emptyList()
)

@Serializable
data class CreateSessionRequest(
    val source: String = "",
    val cwd: String = "",
    val model: String = ""
)

@Serializable
data class CreateSessionResponse(
    val source: String = "",
    val cid: String = "",
    val cwd: String = "",
    val config: SessionConfig = SessionConfig()
)

@Serializable
data class SessionConfigRequest(
    val model: String? = null,
    val thoughtLevel: String? = null,
    val mode: String? = null
)

@Serializable
data class UploadResponse(
    val attachmentId: String = "",
    val mime: String = "",
    val bytes: Long = 0,
    // v1.5.0: the sanitized display name and "image" / "file". A pre-1.5.0
    // bridge omits both (ignoreUnknownKeys + defaults keep decoding intact,
    // and the empty kind reads as "image").
    val name: String = "",
    val kind: String = ""
)

@Serializable
enum class ArtifactKind {
    @SerialName("image") Image,
    @SerialName("html") Html,
    @SerialName("text") Text,
    @SerialName("pdf") Pdf
}

@Serializable
data class Artifact(
    val name: String = "",
    val relPath: String = "",
    val kind: ArtifactKind = ArtifactKind.Text,
    val title: String = "",
    val description: String = "",
    val bytes: Long = 0,
    val updatedMs: Long = 0
)

@Serializable
data class ArtifactList(
    val source: String = "",
    val cid: String = "",
    val artifacts: List<Artifact> = emptyList()
)

@Serializable
data class TurnStat(
    val step: Int = 0,
    val ctx: Int = 0,
    val inTok: Int = 0,
    val cacheTok: Int = 0,
    val outTok: Int = 0,
    val hitRate: Double = 0.0,
    val atMs: Long = 0
)

@Serializable
data class ContextStats(
    val turns: Int = 0,
    val userMessages: Int = 0,
    val compactions: Int = 0,
    val totalInput: Int = 0,
    val totalCacheRead: Int = 0,
    val totalOutput: Int = 0,
    val lastCtx: Int = 0,
    val lastHitRate: Double = 0.0,
    val sessionHitRate: Double = 0.0,
    val warmup: Boolean = false,
    val limit: Int = 0,
    val usagePct: Double = 0.0,
    val cacheSharePct: Double = 0.0,
    val inputSharePct: Double = 0.0,
    val recent: List<TurnStat> = emptyList(),
    val lastActiveMs: Long = 0,
    val serverNowMs: Long = 0
)

@Serializable
data class QuotaWindow(
    val remainingPct: Double = 0.0,
    val resetAt: String = "",
    val resetAtMs: Long = 0
)

@Serializable
data class Quota(
    val weekly: QuotaWindow? = null,
    val fiveHour: QuotaWindow? = null,
    val fetchedAtMs: Long = 0,
    val stale: Boolean = false,
    val error: String = ""
)

@Serializable
data class MonitorStatus(
    val source: String = "",
    val cid: String = "",
    val context: ContextStats? = null,
    val quota: Quota? = null,
    val swarmActive: Boolean = false,
    val swarmMembers: List<String> = emptyList(),
    val atMs: Long = 0,
    val error: String = ""
)

@Serializable
data class ErrorBody(
    val error: String = "",
    val code: String = ""
)

@Serializable
data class HistoryResponse(
    val source: String = "",
    val cid: String = "",
    val cwd: String = "",
    val title: String = "",
    val config: SessionConfig? = null,
    val messages: List<Message> = emptyList(),
    // Nullable on purpose: a bridge that predates the field omits it, and
    // "unknown" must stay distinguishable from a confirmed false.
    val running: Boolean? = null,
    // Nullable (A03 round 4): null = the bridge never sent the field
    // (unknown total, never a confirmed empty timeline); 0 = the host
    // explicitly confirms the timeline is empty.
    @SerialName("total_seq") val totalSeq: Long? = null,
    // Phase 11 (v1.3.1): the Seq numbering system this page was read with.
    // [TIMELINE_VERSION_TRANSCRIPT] = deterministic transcript-file Seq;
    // 0 = the field was absent (pre-v1.3.1 bridge, or the session/load
    // fallback for a session with no transcript file). A plain Int with a
    // default — not nullable — because "the host said 0" and "the host said
    // nothing" both mean "unknown timeline" to us and neither may ever be
    // read as "matches the cache".
    @SerialName("timeline_version") val timelineVersion: Int = 0,
    // The desktop turn's checklist at the time of the page. Only a
    // NON-EMPTY list is applied; absent (older bridge / nothing to say) and
    // an empty array are the same thing here — the phone keeps the steps it
    // already shows. No clear semantics exist on the wire (`omitempty`).
    val steps: List<TodoStep>? = null
)

// ---------------------------------------------------------------------------
// Phase 10 (step 10.1): the one-shot aggregate behind GET /api/v1/activity
// ---------------------------------------------------------------------------

/**
 * One outstanding tool approval, flattened across every source, so the
 * phone can show a global inbox without opening each session first. The
 * bridge omits an empty sessionTitle; the default covers that.
 */
@Serializable
data class PendingPermissionItem(
    val source: String = "",
    val cid: String = "",
    val sessionTitle: String = "",
    val request: PermissionRequest = PermissionRequest()
)

/** One outstanding agent question, flattened the same way. */
@Serializable
data class PendingQuestionItem(
    val source: String = "",
    val cid: String = "",
    val sessionTitle: String = "",
    val question: Question = Question()
)

/** One session with a live turn on the bridge right now. */
@Serializable
data class RunningSessionItem(
    val source: String = "",
    val cid: String = "",
    val title: String = "",
    val startedMs: Long = 0
)

/**
 * Every pending card of every source, every running turn, and the bridge's
 * clock so the phone can bucket "today" without trusting its own timezone.
 * The bridge always sends three arrays (never null); the defaults keep a
 * frame from a newer or older bridge decodable either way.
 */
@Serializable
data class ActivityResponse(
    val permissions: List<PendingPermissionItem> = emptyList(),
    val questions: List<PendingQuestionItem> = emptyList(),
    val running: List<RunningSessionItem> = emptyList(),
    val serverNowMs: Long = 0
)
