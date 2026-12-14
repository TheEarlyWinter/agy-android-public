// Package protocol holds the types exchanged between the phone app and the
// agy-bridge daemon: the HTTP payloads, the WebSocket frames, and the
// normalized view of an ACP session. It depends on the standard library only.
package protocol

// Source names an Antigravity data source on the host.
type Source string

const (
	// SourceDesktop reads the desktop app's data (agy acp --app-data-dir antigravity).
	//
	// It is the only source left: the former CLI source was removed together
	// with its on-host process and its own data directory.
	SourceDesktop Source = "desktop"
)

// Valid reports whether s is a known source. Only desktop exists now, so any
// other value (including the retired "cli") is rejected.
func (s Source) Valid() bool { return s == SourceDesktop }

// AppDataDir maps a source to the --app-data-dir value agy expects.
func (s Source) AppDataDir() string { return "antigravity" }

// DirName maps a source to its directory name under %USERPROFILE%\.gemini.
func (s Source) DirName() string { return s.AppDataDir() }

// ACPArgs is the argv agy is launched with for a source, without the executable
// itself: "acp --app-data-dir <dir> --process-per-session". The bridge and the
// doctor probe both use it, so the diagnostic can never drift from what the
// daemon actually runs.
func (s Source) ACPArgs() []string {
	return []string{"acp", "--app-data-dir", s.AppDataDir(), "--process-per-session"}
}

// Role classifies a normalized message.
type Role string

const (
	RoleUser      Role = "user"
	RoleAssistant Role = "assistant"
	RoleThought   Role = "thought"
	RoleTool      Role = "tool"
	RoleSystem    Role = "system"
)

// ToolCall is one tool invocation inside a session.
type ToolCall struct {
	ID      string `json:"id,omitempty"`
	Title   string `json:"title,omitempty"`
	Kind    string `json:"kind,omitempty"`    // read / edit / execute / fetch / think ...
	Status  string `json:"status,omitempty"`  // pending / in_progress / completed / failed
	Command string `json:"command,omitempty"` // for execute
	Path    string `json:"path,omitempty"`    // for file tools
	Output  string `json:"output,omitempty"`  // short summary, never the whole file
	AtMs    int64  `json:"atMs,omitempty"`
}

// TodoStep is one item of the desktop agent's step list: the `update_steps`
// tool call the desktop app renders as its live checklist, and the `plan`
// session update that carries the same list over ACP. The list is always a
// full replacement — a new update overwrites the previous one, it never
// patches it.
//
// There is NO "clear the list" signal on this wire, on purpose: both the
// `steps` keys below are omitempty and the bridge never sends an empty array,
// so an absent key always means "keep what you have". A finished checklist is
// expressed by folding every entry to done/skipped, not by deleting the list —
// a client that treated [] as "clear" would be implementing a message this
// protocol cannot send.
type TodoStep struct {
	Title string `json:"title"`
	// Status is one of the five values below. A value the bridge does not
	// recognise is passed through verbatim, and the phone renders it as
	// pending (see StepStatusRendersAsPending).
	Status string `json:"status"`
}

// The only status values the contract allows. Anything else is "unknown":
// echoed unchanged, drawn as pending.
const (
	StepPending    = "pending"
	StepInProgress = "in_progress"
	StepDone       = "done"
	StepSkipped    = "skipped"
	StepFailed     = "failed"
)

// StepStatusRendersAsPending reports whether a status is foreign to the
// contract and must be drawn as pending.
func StepStatusRendersAsPending(status string) bool {
	switch status {
	case StepPending, StepInProgress, StepDone, StepSkipped, StepFailed:
		return false
	}
	return true
}

// Diff is one file change reported by the agent.
type Diff struct {
	Path    string `json:"path"`
	OldText string `json:"oldText,omitempty"`
	NewText string `json:"newText,omitempty"`
	AtMs    int64  `json:"atMs,omitempty"`
	// Truncated marks OldText/NewText as previews cut by the bridge for the
	// live frame; the full texts still arrive with the session history.
	Truncated bool `json:"truncated,omitempty"`
}

// Message is one normalized entry of a session's timeline.
type Message struct {
	ID      string    `json:"id"`
	Role    Role      `json:"role"`
	Text    string    `json:"text,omitempty"`
	Thought string    `json:"thought,omitempty"`
	Tool    *ToolCall `json:"tool,omitempty"`
	Diff    *Diff     `json:"diff,omitempty"`
	AtMs    int64     `json:"atMs,omitempty"`
	// Seq is the message's stable position in this session's timeline
	// (1-based, assigned by the bridge's builder in order). It is the
	// incremental-sync cursor: history?since_seq=N returns Seq > N.
	Seq int64 `json:"seq,omitempty"`
	// Images holds user-uploaded pictures attached to a RoleUser message as
	// slash-separated paths relative to brain/<cid>/ (for example
	// ".user_uploaded/media_1796832776017_f8195494.jpg"). Pure addition:
	// omitempty keeps legacy frames byte-identical and older clients simply
	// ignore the key when a newer bridge sends it.
	Images []string `json:"images,omitempty"`
	// ClientMessageID is the sending phone's per-message id for a
	// prompt/steer (audit A06): the bridge echoes it in prompt_ack,
	// error and external_busy frames and stamps it on the turn's user
	// Message, so the phone can match its optimistic echo by identity
	// instead of by identical text. Pure addition; older bridges ignore
	// it and older phones never send it.
	ClientMessageID string `json:"clientMessageId,omitempty"`
}

// PermissionOption is one button of an approval card.
type PermissionOption struct {
	OptionID string `json:"optionId"`
	Name     string `json:"name"`
	Kind     string `json:"kind,omitempty"` // allow_once / allow_always / reject_once / reject_always
}

// PermissionRequest is a pending tool approval, kept on the bridge until the
// user answers or cancels so that a reconnecting phone gets the card again.
type PermissionRequest struct {
	ID        string             `json:"id"`
	Source    Source             `json:"source"`
	SessionID string             `json:"sessionId"`
	ToolName  string             `json:"toolName"`
	Title     string             `json:"title,omitempty"`
	Command   string             `json:"command,omitempty"`
	Paths     []string           `json:"paths,omitempty"`
	Options   []PermissionOption `json:"options"`
	AtMs      int64              `json:"atMs"`
}

// QuestionOption is one choice of a question card.
type QuestionOption struct {
	OptionID    string `json:"optionId"`
	Label       string `json:"label"`
	Description string `json:"description,omitempty"`
}

// QuestionItem is one question inside an agent question card. A single
// ask_question call can carry several questions (v1.4.1); Items lists them
// all, and the top-level Question fields mirror Items[0] whenever the list
// is non-empty so older clients keep rendering the first question exactly
// as before. Pure addition.
type QuestionItem struct {
	ID          string           `json:"id,omitempty"`
	Question    string           `json:"question"`
	MultiSelect bool             `json:"multiSelect,omitempty"`
	AllowCustom bool             `json:"allowCustom,omitempty"`
	Options     []QuestionOption `json:"options"`
}

// Question is an agent question that needs the user's answer.
type Question struct {
	ID          string           `json:"id"`
	Source      Source           `json:"source"`
	SessionID   string           `json:"sessionId"`
	Header      string           `json:"header,omitempty"`
	Question    string           `json:"question"`
	MultiSelect bool             `json:"multiSelect"`
	Options     []QuestionOption `json:"options"`
	AtMs        int64            `json:"atMs"`
	// Items carries every question of a multi-question ask (v1.4.1). When
	// there is exactly one question the bridge fills both Items (length 1)
	// and the top-level fields above. Absent on frames from older bridges.
	Items []QuestionItem `json:"items,omitempty"`
	// AllowCustom reports whether the first question accepts a free-form
	// answer in addition to its options (the desktop UI always offers an
	// "Other" row). Per-question values live in Items[].AllowCustom.
	AllowCustom bool `json:"allowCustom,omitempty"`
}

// SessionSummary is one row of the session list.
type SessionSummary struct {
	CID       string `json:"cid"`
	Source    Source `json:"source"`
	Title     string `json:"title"`
	CWD       string `json:"cwd,omitempty"`
	UpdatedMs int64  `json:"updatedMs"`
	Pending   bool   `json:"pending"` // has a pending approval or question
	// LastAssistantAt is when the newest assistant reply finished (ms),
	// read from the bridge's own transcript state only. Zero when the
	// bridge has not seen a finished reply for this session.
	LastAssistantAt int64 `json:"last_assistant_at,omitempty"`
	// Pinned / CustomTitle / Archived are the phone's own presentation
	// metadata (v1.5.0, F5), merged in from state/session_meta.json. Title
	// always stays the host's own title: a client shows
	// customTitle.ifEmpty{title} and searches BOTH strings. Archived is a
	// soft hide only — no brain/<cid> directory is ever touched.
	Pinned      bool   `json:"pinned,omitempty"`
	CustomTitle string `json:"customTitle,omitempty"`
	Archived    bool   `json:"archived,omitempty"`
}

// ModelOption is one selectable Gemini model.
type ModelOption struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// ConfigOption is one selectable value of a session config axis.
type ConfigOption struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// SessionConfig is the model / thought level / mode a session runs with, and
// the alternatives the agent offers.
type SessionConfig struct {
	Model         string         `json:"model"`
	ThoughtLevel  string         `json:"thoughtLevel"`
	Mode          string         `json:"mode"`
	Models        []ModelOption  `json:"models"`
	ThoughtLevels []ConfigOption `json:"thoughtLevels"`
	Modes         []ConfigOption `json:"modes"`
}

// ---------------------------------------------------------------------------
// WebSocket frames
// ---------------------------------------------------------------------------

// Frame types, phone -> bridge.
const (
	ClientPrompt          = "prompt"
	ClientSteer           = "steer"
	ClientCancel          = "cancel"
	ClientPermissionReply = "permission_reply"
	ClientQuestionReply   = "question_reply"
	ClientSubscribe       = "subscribe"
	// ClientUnsubscribe cancels the active-session sync watch when the phone
	// leaves the chat page (phase 8). Old clients simply never send it.
	ClientUnsubscribe = "unsubscribe"
	// ClientCancelQueued withdraws one message the bridge is holding because
	// the desktop app is busy on that session (phase 10, step 10.5.2). It
	// carries Source, CID and the QueueID of the desktop_busy_queued frame.
	ClientCancelQueued = "cancel_queued"
)

// Frame types, bridge -> phone.
const (
	ServerTextDelta          = "text_delta"
	ServerThoughtDelta       = "thought_delta"
	ServerToolCall           = "tool_call"
	ServerDiff               = "diff"
	ServerPermissionRequest  = "permission_request"
	ServerPermissionResolved = "permission_resolved"
	ServerQuestion           = "question"
	ServerQuestionResolved   = "question_resolved"
	ServerTurnDone           = "turn_done"
	ServerMonitorTick        = "monitor_tick"
	ServerError              = "error"
	ServerHello              = "hello"
	// ServerHistorySync carries messages appended on the host (desktop app)
	// while the phone sat in the chat: seq > the client's cursor, capped at
	// 40 per frame (Truncated asks the phone to pull the rest with since_seq).
	ServerHistorySync = "history_sync"
	// ServerSessionsDirty is the light list nudge: one session's transcript
	// moved, so the phone re-sorts and re-lights its unread dot.
	ServerSessionsDirty = "sessions_dirty"
	// ServerExternalBusy is the anti-collision soft stop: the host just wrote
	// to this session, the bridge already synced it, and the pending prompt
	// was NOT sent. Text echoes the held-back draft so the phone restores it.
	ServerExternalBusy = "external_busy"
	// ServerPromptAck confirms one prompt/steer was accepted for
	// processing (registered/preparing), keyed by ClientMessageID. It is
	// NOT a completion receipt: the turn's own frames follow. A non-empty
	// Error on this frame instead means the send was rejected.
	ServerPromptAck = "prompt_ack"
	// ServerPendingSnapshot is the authoritative outstanding
	// permission/question set of one session, pushed right after a
	// subscribe (audit A07): the phone reconciles its cards against it
	// instead of only ever appending. Pure addition.
	ServerPendingSnapshot = "pending_snapshot"
	// ServerDesktopBusyQueued tells the phone its prompt was NOT sent
	// because the desktop app is still working on that session: the message
	// sits in the bridge's queue and goes out by itself once the desktop
	// settles (phase 10, step 10.5.2). Text echoes the held draft, QueueID
	// identifies it for cancel_queued and for the later cleared frame.
	ServerDesktopBusyQueued = "desktop_busy_queued"
	// ServerDesktopQueueCleared retires one queued message: Reason
	// "dispatched" (sent now), "canceled" (withdrawn by the phone) or
	// "timeout" (gave up after the queue deadline).
	ServerDesktopQueueCleared = "desktop_queue_cleared"
	// ServerQueueCancelResult is the targeted answer to one cancel_queued
	// request (review fix 2): Reason "canceled" (withdrawn — safe to
	// restore the draft / send a replacement), "already_started" (the
	// dispatcher claimed it — never resend, never restore), or
	// "not_found" (this bridge holds no such item and no retirement
	// record — e.g. it restarted; the phone must ask the user). A consumed
	// desktop_queue_cleared(canceled) broadcast is an equivalent
	// confirmation for clients that predate this frame.
	ServerQueueCancelResult = "queue_cancel_result"
	// ServerStepsUpdate carries the desktop agent's step list (the same list
	// the desktop app draws as its checklist) whenever it changes: a live
	// `plan` session update, a live `update_steps` tool call, or the disk
	// reader seeing one. Steps is the FULL list, replacing whatever the phone
	// held — never a diff. The bridge only emits this frame when the list
	// actually moved, and always with a non-empty list: an update that carries
	// nothing is "no information" rather than "cleared", and there is no
	// clear signal on this wire at all (see TodoStep). Pure addition: older
	// phones ignore the frame type.
	ServerStepsUpdate = "steps_update"
	// ServerQueueSnapshot is the authoritative held-queue set for one
	// session, pushed right after every subscribe (review fix 3): a phone
	// whose process restarted rebuilds its queue cards (and their cancel
	// ids) from it instead of silently losing the held messages. Items
	// carry State "dispatching" when the dispatcher has already claimed
	// them (no longer cancellable).
	ServerQueueSnapshot = "queue_snapshot"
	// ServerSessionConfig pushes a session's fresh config axes (model /
	// thought level / mode + catalogs) when the bridge learns them after
	// the phone already opened the chat — the config warm-up finishing on
	// a cold bridge, or a live config_option_update. Without it a phone
	// that opened a session on a just-restarted bridge sits on empty
	// placeholders forever (v1.4.1). Pure addition: older clients ignore
	// the frame type.
	ServerSessionConfig = "session_config"
)

// QueuedItem is one held prompt as the bridge reports it in a
// queue_snapshot (review fix 3). Pure addition; older clients ignore it.
type QueuedItem struct {
	QueueID         string   `json:"queueId,omitempty"`
	ClientMessageID string   `json:"clientMessageId,omitempty"`
	Text            string   `json:"text,omitempty"`
	Images          []string `json:"images,omitempty"`
	Reason          string   `json:"reason,omitempty"`
	AtMs            int64    `json:"atMs,omitempty"`
	State           string   `json:"state,omitempty"` // "queued" | "dispatching"
}

// ClientFrame is the single shape of an upstream WebSocket message.
type ClientFrame struct {
	Type      string   `json:"type"`
	Source    Source   `json:"source,omitempty"`
	CID       string   `json:"cid,omitempty"`
	Text      string   `json:"text,omitempty"`
	RequestID string   `json:"requestId,omitempty"`
	OptionID  string   `json:"optionId,omitempty"`
	Allowed   bool     `json:"allowed,omitempty"`
	Answers   []string `json:"answers,omitempty"`
	// ItemAnswers carries per-question answers for a multi-question card
	// (v1.4.1): question item id ("q1", or the index "0", "1", …) -> the
	// chosen option ids / labels / custom texts for that question. Pure
	// addition; single-question replies keep using Answers alone.
	ItemAnswers map[string][]string `json:"itemAnswers,omitempty"`
	Images    []string `json:"images,omitempty"` // attachment ids from /upload
	// Force skips the phase-8 anti-collision soft stop after the user taps
	// "still send" on the external_busy card.
	Force bool `json:"force,omitempty"`
	// ClientMessageID identifies one prompt/steer from the sending phone
	// (audit A06); see Message.ClientMessageID. Pure addition.
	ClientMessageID string `json:"clientMessageId,omitempty"`
	// QueueID names one queued prompt for ClientCancelQueued (phase 10).
	// Pure addition; older bridges ignore it.
	QueueID string `json:"queueId,omitempty"`
}

// ServerFrame is the single shape of a downstream WebSocket message.
type ServerFrame struct {
	Type       string             `json:"type"`
	Source     Source             `json:"source,omitempty"`
	CID        string             `json:"cid,omitempty"`
	MessageID  string             `json:"messageId,omitempty"`
	Delta      string             `json:"delta,omitempty"`
	Message    *Message           `json:"message,omitempty"`
	Permission *PermissionRequest `json:"permission,omitempty"`
	Question   *Question          `json:"question,omitempty"`
	Monitor    *MonitorStatus     `json:"monitor,omitempty"`
	Error      string             `json:"error,omitempty"`
	StopReason string             `json:"stopReason,omitempty"`
	AtMs       int64              `json:"atMs,omitempty"`

	// Phase-8 external-sync fields (pure addition; absent on older frames).
	// Messages carries a history_sync increment (seq > cursor, <= 40).
	Messages []Message `json:"messages,omitempty"`
	// TotalSeq is the newest Seq in the whole timeline after the sync.
	TotalSeq int64 `json:"totalSeq,omitempty"`
	// LastAssistantAt is the newest finished-reply time (ms), 0 when unknown.
	LastAssistantAt int64 `json:"lastAssistantAt,omitempty"`
	// UpdatedMs is the transcript's mtime for sessions_dirty / history_sync.
	UpdatedMs int64 `json:"updatedMs,omitempty"`
	// Truncated marks a history_sync cut at the 40-message cap: the phone
	// must pull the remainder with since_seq pagination.
	Truncated bool `json:"truncated,omitempty"`
	// Text echoes the held-back prompt text on external_busy so the phone
	// can restore its draft verbatim.
	Text string `json:"text,omitempty"`
	// ClientMessageID ties prompt_ack / error / external_busy frames to
	// the exact client send they accept or reject (audit A06).
	ClientMessageID string `json:"clientMessageId,omitempty"`
	// Permissions/Questions carry the pending_snapshot set (audit A07).
	Permissions []PermissionRequest `json:"permissions,omitempty"`
	Questions   []Question          `json:"questions,omitempty"`

	// Phase-10 desktop-busy queue fields (pure addition; all omitempty so
	// every older frame stays byte-identical).
	// QueueID names the queued prompt on desktop_busy_queued /
	// desktop_queue_cleared.
	QueueID string `json:"queueId,omitempty"`
	// Images echoes the attachment ids of a held draft, so the phone can
	// restore the exact message (text + pictures) when the user cancels.
	Images []string `json:"images,omitempty"`
	// Reason says why a busy/inbox frame fired: desktop_running_step /
	// desktop_pending_tool / desktop_recent_write on the way in, and
	// dispatched / canceled / timeout on the way out. On
	// queue_cancel_result it is canceled / already_started / not_found.
	Reason string `json:"reason,omitempty"`
	// QueueVersion is the per-session queue mutation counter (review
	// fix 2/3): every enqueue/cancel/claim/timeout bumps it exactly once
	// and stamps the frames that announce the mutation, so snapshot and
	// event application on the phone can ignore stale arrivals. Zero on
	// frames from older bridges (unversioned: apply unconditionally).
	QueueVersion int64 `json:"queueVersion,omitempty"`
	// QueueEpoch identifies the bridge process incarnation that produced
	// this queue frame (review fix 3 follow-up): queueVersion restarts
	// at 1 on every bridge restart, so (epoch, version) together are the
	// ordering key — a version drop alone cannot distinguish "restarted
	// bridge" from "stale frame". Empty on frames from older bridges.
	QueueEpoch string `json:"queueEpoch,omitempty"`
	// Queued carries the authoritative held-queue set on a
	// queue_snapshot frame (review fix 3); empty on every other frame.
	Queued []QueuedItem `json:"queued,omitempty"`
	// TimelineVersion rides along with history_sync (v1.3.1) so a phone
	// that reconnected mid-session learns the numbering before it merges
	// the increment. Zero means the legacy replay produced these Seq.
	TimelineVersion int `json:"timeline_version,omitempty"`
	// StaleBaseline marks a history_sync whose rows are a whole timeline the
	// phone cannot merge into what it holds: the session file was truncated
	// or rewritten behind the bridge, or the bridge rebuilt its reader from
	// scratch. Messages then carries the baseline itself (possibly empty,
	// when the file was cut to nothing) and TotalSeq is its length, so a
	// client must replace the conversation instead of upserting rows into a
	// cache numbered by a timeline that no longer exists. Pure addition:
	// clients that do not know the key merge exactly as before, and it is
	// absent (false) on every ordinary increment.
	StaleBaseline bool `json:"stale_baseline,omitempty"`

	// Steps carries the desktop agent's step list: the full replacement list
	// on a steps_update frame, and the current list riding along with a
	// history_sync so a phone that missed the live frame still converges.
	// Pure addition (omitempty): absent on every frame that predates it, and
	// on any frame with nothing to say. omitempty also means the bridge can
	// never transmit an empty array — absent is the only encoding of "no
	// list", and it always means "keep what you have" (see TodoStep: there is
	// no clear signal on this wire).
	Steps []TodoStep `json:"steps,omitempty"`

	// Config carries the session's config axes on a session_config frame
	// (v1.4.1): the bridge emits it when a cold-start warm-up lands or a
	// live config change arrives mid-chat. Pure addition.
	Config *SessionConfig `json:"config,omitempty"`
}

// ---------------------------------------------------------------------------
// HTTP payloads
// ---------------------------------------------------------------------------

// PairRequest opens the short one-time pairing window.
type PairRequest struct {
	Code       string `json:"code"`
	DeviceName string `json:"deviceName"`
}

// PairResponse carries the credentials of a newly paired device.
type PairResponse struct {
	DeviceID     string `json:"deviceId"`
	DeviceSecret string `json:"deviceSecret"` // 256-bit, base64url
}

// Meta is what the phone needs before showing anything.
type Meta struct {
	Sources      []SourceInfo `json:"sources"`
	DefaultModel string       `json:"defaultModel,omitempty"`
	AppName      string       `json:"appName"`
	// Hostname is the host computer's name for the phone's labels; the
	// bridge defaults it to os.Hostname() and -host-name / AGY_HOST_NAME
	// can override it.
	Hostname      string `json:"hostname,omitempty"`
	ProtocolMajor int    `json:"protocolMajor"`
	// Models/ThoughtLevels/Modes are the Gemini-only catalog the agent
	// advertises, so the phone can render the model picker before opening a
	// session. Appended in stage 1; unset means "ask the agent on session/new".
	Models        []ModelOption  `json:"models,omitempty"`
	ThoughtLevels []ConfigOption `json:"thoughtLevels,omitempty"`
	Modes         []ConfigOption `json:"modes,omitempty"`
	// ApprovalPolicy is a read-only label for the phone's settings page, e.g.
	// "follow_desktop (auto)" or "ask". Empty when the bridge predates it.
	//
	// Scope note: the bridge's auto-approval covers EVERY non-high-risk
	// permission request (file edits and MCP tools included), not just the
	// command-only scope the desktop's EAGER policy applies to. Questions
	// (ask_question) and the destructive/credential blocklist always ask.
	ApprovalPolicy string `json:"approvalPolicy,omitempty"`
	// DefaultCWD is where the host would start a new session when the phone
	// leaves the working directory blank: the newest directory it has
	// actually worked in, else the bridge's own working directory. Empty
	// when the host cannot tell, which means "let the agent decide".
	//
	// Added in v1.5.0 (F2); pure addition, absent on older bridges.
	DefaultCWD string `json:"defaultCwd,omitempty"`
	// RecentCWDs are the working directories the host has used lately,
	// newest first, already deduplicated and capped (12), so the phone can
	// offer them as one-tap chips in the new-session sheet instead of
	// making the user type a path. Absent when the host has nothing to
	// suggest — clients then fall back to the directories carried by their
	// own session cache.
	//
	// Added in v1.5.0 (F2); pure addition, absent on older bridges.
	RecentCWDs []string `json:"recentCwds,omitempty"`
}

// SourceInfo describes one data source.
type SourceInfo struct {
	Source      Source `json:"source"`
	Available   bool   `json:"available"`
	Unavailable string `json:"unavailable,omitempty"` // why, in Chinese, when Available is false
}

// CreateSessionRequest starts a session on one source.
type CreateSessionRequest struct {
	Source Source `json:"source"`
	CWD    string `json:"cwd,omitempty"`
	Model  string `json:"model,omitempty"`
}

// SessionConfigRequest changes a live session's settings.
type SessionConfigRequest struct {
	Model        *string `json:"model,omitempty"`
	ThoughtLevel *string `json:"thoughtLevel,omitempty"`
	Mode         *string `json:"mode,omitempty"`
}

// UploadResponse returns the id a prompt frame references.
type UploadResponse struct {
	AttachmentID string `json:"attachmentId"`
	MIME         string `json:"mime"`
	Bytes        int64  `json:"bytes"`
	// Name is the display file name the host stored, already sanitized
	// (v1.5.0). Empty for pictures uploaded by pre-1.5.0 clients; older
	// phones ignore the key.
	Name string `json:"name,omitempty"`
	// Kind is "image" for pictures and "file" for documents / text / code
	// (v1.5.0). Empty means "image" on pre-1.5.0 bridges, so a client that
	// does not know the field keeps its old picture-only behaviour.
	Kind string `json:"kind,omitempty"`
}

// ArtifactKind is what a gallery entry is.
type ArtifactKind string

const (
	ArtifactImage ArtifactKind = "image"
	ArtifactHTML  ArtifactKind = "html"
	ArtifactText  ArtifactKind = "text"
	ArtifactPDF   ArtifactKind = "pdf"
)

// Artifact is one file produced by a session.
type Artifact struct {
	Name        string       `json:"name"`
	RelPath     string       `json:"relPath"`
	Kind        ArtifactKind `json:"kind"`
	Title       string       `json:"title,omitempty"`
	Description string       `json:"description,omitempty"`
	Bytes       int64        `json:"bytes"`
	UpdatedMs   int64        `json:"updatedMs"`
}

// ArtifactList is the response of GET /api/v1/artifacts.
type ArtifactList struct {
	Source    Source     `json:"source"`
	CID       string     `json:"cid"`
	Artifacts []Artifact `json:"artifacts"`
}

// ---------------------------------------------------------------------------
// Monitor
// ---------------------------------------------------------------------------

// TurnStat is one assistant turn's token accounting.
type TurnStat struct {
	Step     int     `json:"step"`
	Ctx      int     `json:"ctx"`
	InTok    int     `json:"inTok"`
	CacheTok int     `json:"cacheTok"`
	OutTok   int     `json:"outTok"`
	HitRate  float64 `json:"hitRate"`
	AtMs     int64   `json:"atMs"`
}

// ContextStats is the context/cache snapshot of one session.
type ContextStats struct {
	Turns          int        `json:"turns"`
	UserMessages   int        `json:"userMessages"`
	Compactions    int        `json:"compactions"`
	TotalInput     int        `json:"totalInput"`
	TotalCacheRead int        `json:"totalCacheRead"`
	TotalOutput    int        `json:"totalOutput"`
	LastCtx        int        `json:"lastCtx"`
	LastHitRate    float64    `json:"lastHitRate"`
	SessionHitRate float64    `json:"sessionHitRate"`
	Warmup         bool       `json:"warmup"`
	Limit          int        `json:"limit"`
	UsagePct       float64    `json:"usagePct"`
	CacheSharePct  float64    `json:"cacheSharePct"`
	InputSharePct  float64    `json:"inputSharePct"`
	Recent         []TurnStat `json:"recent"`
	LastActiveMs   int64      `json:"lastActiveMs"`
	ServerNowMs    int64      `json:"serverNowMs"`
}

// QuotaWindow is one reset window of the official quota.
type QuotaWindow struct {
	RemainingPct float64 `json:"remainingPct"`
	ResetAt      string  `json:"resetAt,omitempty"`
	ResetAtMs    int64   `json:"resetAtMs,omitempty"`
}

// Quota is the Gemini-only slice of agy usage --json.
type Quota struct {
	Weekly      *QuotaWindow `json:"weekly,omitempty"`
	FiveHour    *QuotaWindow `json:"fiveHour,omitempty"`
	FetchedAtMs int64        `json:"fetchedAtMs"`
	Stale       bool         `json:"stale"`
	Error       string       `json:"error,omitempty"`
}

// MonitorStatus is the one-shot aggregate the drawer renders from.
type MonitorStatus struct {
	Source       Source        `json:"source"`
	CID          string        `json:"cid"`
	Context      *ContextStats `json:"context,omitempty"`
	Quota        *Quota        `json:"quota,omitempty"`
	SwarmActive  bool          `json:"swarmActive"`
	SwarmMembers []string      `json:"swarmMembers,omitempty"`
	AtMs         int64         `json:"atMs"`
	// Error explains why Context is nil (no session yet, unreadable
	// transcript). It is informational: the phone still renders quota.
	Error string `json:"error,omitempty"`
}

// ErrorBody is the JSON body of every non-2xx response.
type ErrorBody struct {
	Error string `json:"error"`
	Code  string `json:"code,omitempty"`
}

// HistoryResponse is the body of
// GET /api/v1/sessions/{cid}/history?source=... — the normalized replay of a
// session plus the config axes the agent reported for it.
type HistoryResponse struct {
	Source   Source         `json:"source"`
	CID      string         `json:"cid"`
	CWD      string         `json:"cwd,omitempty"`
	Title    string         `json:"title,omitempty"`
	Config   *SessionConfig `json:"config,omitempty"`
	Messages []Message      `json:"messages"`
	// Running says a turn is still generating on the bridge, so a phone
	// resyncing after a reconnect knows whether the end state it sees is
	// final or merely the latest snapshot.
	// No omitempty: false is a meaningful "turn finished" a resyncing
	// phone must be able to tell apart from an old bridge that never
	// sent the field. Older clients decode the extra false harmlessly.
	Running bool `json:"running"`
	// TotalSeq is the newest message Seq in the whole timeline (before
	// paging): the cursor a phone stores for its next incremental fetch.
	// No omitempty (audit A03 round 4): an explicit 0 means "host
	// confirms the timeline is empty", which clients must be able to
	// tell apart from an older bridge that never sends the field.
	TotalSeq int64 `json:"total_seq"`
	// TimelineVersion names which numbering produced Seq. Zero (absent)
	// is the legacy ACP session/load replay, 1 the phase-8 bridge
	// snapshot, and TimelineVersionTranscript (2) the deterministic
	// transcript reader (v1.3.1). Deleting and merging two different
	// numbering schemes in one cache is what duplicated bubbles after
	// the upgrade, so a client that sees a version it did not store
	// rebuilds that one session instead of merging. Pure addition:
	// omitempty keeps legacy responses byte-identical.
	TimelineVersion int `json:"timeline_version,omitempty"`
	// Steps is the live step list (the `update_steps` checklist) as of this
	// timeline: the full list, newest replacement wins. Pure addition:
	// omitempty keeps legacy responses byte-identical and older clients
	// ignore the key. Absent means "no list known", never "cleared" — this
	// wire has no clear signal (see TodoStep).
	Steps []TodoStep `json:"steps,omitempty"`
}

// TimelineVersionTranscript marks a timeline whose Seq/IDs come from the
// deterministic transcript reader (bridge v1.3.1): same file, same numbers,
// every time it is rebuilt.
const TimelineVersionTranscript = 2

// CreateSessionResponse is the body of POST /api/v1/sessions. The id is the
// ACP sessionId, which is also the brain/<cid> directory name.
type CreateSessionResponse struct {
	Source Source        `json:"source"`
	CID    string        `json:"cid"`
	CWD    string        `json:"cwd,omitempty"`
	Config SessionConfig `json:"config"`
}
