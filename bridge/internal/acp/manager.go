// Package acp owns the official `agy acp` subprocesses.
//
// One front process is started per data source, lazily, with
// `--process-per-session`, so the agent itself gives every session an isolated
// worker process; the manager adds per-session state isolation, a write lock per
// (source, sessionId), idle reclaim and crash recovery. stdout is JSON-RPC only:
// stderr is captured into a ring buffer for diagnostics and never parsed.
package acp

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"agy-android/shared/protocol"
)

// ErrPendingExpired means the approval/question card outlived its turn.
var ErrPendingExpired = errors.New("该审批已失效（对应回合已结束或进程已重启）")

// ErrClosed means Close was called.
var ErrClosed = errors.New("bridge 正在关闭")

// Options configures a Manager.
type Options struct {
	Exe         string        // path to agy.exe
	GenDir      string        // %USERPROFILE%\.gemini
	StateDir    string        // bridge/state
	IdleTimeout time.Duration // reclaim a source process after this idle time
	Logger      *log.Logger
	Sink        Emitter
	Env         []string
	// ApprovalPolicy is the -approval-policy value: follow_desktop (default,
	// mirrors the desktop app's autoExecutionPolicy), ask, or auto.
	ApprovalPolicy string
	// SkipPermissions passes --dangerously-skip-permissions to agy acp. The
	// agent then stops asking; any request that still arrives is treated as
	// auto-approvable (minus questions and the high-risk list).
	SkipPermissions bool
}

// Image is one prompt attachment. Pictures keep the pre-1.5.0 shape (MIME +
// Data); documents, text and code files additionally carry Kind == "file" and
// the display Name plus the absolute FilePath of the read-only host copy the
// agent's read_file can open (v1.5.0). Kind is "" for every legacy caller and
// means "image", so old call sites keep compiling and behaving unchanged.
type Image struct {
	MIME string
	Data []byte
	Kind string
	Name string
	// FilePath is the host-absolute path of the stored copy. It is only set
	// for Kind == "file" payloads the server materialised.
	FilePath string
}

type sourceState struct {
	source protocol.Source

	bootMu sync.Mutex // one start at a time
	client *conn

	available bool
	reason    string
	checkedAt time.Time
	lastUsed  time.Time
}

type sessionState struct {
	source protocol.Source
	cid    string

	// mu is the wire lock: one session/load replay or one session/prompt at a
	// time on a session. ACP session/update notifications carry no request id,
	// so a replay running next to a turn would interleave its chunks with the
	// turn's and there would be no way to tell them apart. Holding it is
	// therefore only ever done by a caller that owns the stream, and a reader
	// that cannot take it must answer from the snapshot instead of waiting.
	mu       sync.Mutex
	client   *conn
	lastUsed time.Time
	// queueMu guards queue alone, deliberately apart from the wire lock mu:
	// a steer appended (or a cancel clearing the queue) while a turn runs
	// must never wait for the whole turn to finish. The queue is only ever
	// popped by the Prompt loop, which holds mu but takes queueMu briefly.
	queueMu sync.Mutex
	queue   []string
	busy    atomic.Bool

	// Turn registry (audit A08): every prompt/steer that has been
	// accepted but not yet finished registers here synchronously, before
	// any async preparation (attachment loading, worker attach). A
	// cancel that lands while the turn is still preparing marks exactly
	// the registrations that exist at that instant; the turn re-checks
	// before attach and again before session/prompt and aborts without
	// issuing. busy is derived from this registry, so a second queued
	// prompt can never be clobbered to "idle" by the first one's exit.
	turnMu   sync.Mutex
	turns    map[uint64]*turnReg
	nextTurn uint64

	// issueMu is the prompt/cancel serialization point (audit A08
	// round 2): the cancelled check and the session/prompt WRITE happen
	// inside it, and Cancel marks registrations inside it too. Whoever
	// takes it first wins the order — no TOCTOU gap between "check" and
	// "the frame reached the agent". Held only for the write itself.
	issueMu sync.Mutex

	// metaMu guards title/cwd/cfg. It is deliberately separate from mu: the
	// session/update handler runs on the process reader goroutine, which must
	// never block on a lock held across a long session/prompt call.
	metaMu sync.Mutex
	title  string
	cwd    string
	cfg    protocol.SessionConfig
	// lastAssistantMs is when the newest assistant reply finished, for the
	// list's unread marker. Set at endTurn; restored from replayed message
	// timestamps when they carry any.
	lastAssistantMs int64
	// steps is the desktop agent's step list (the update_steps checklist) as
	// of the newest update, live or from disk. Always the FULL list: every
	// source of it is a full replacement. metaMu-guarded with the rest of the
	// session metadata, so the reader goroutine never blocks on the wire lock.
	steps []protocol.TodoStep

	// histMu guards the normalized transcript snapshot: hist is the session as
	// of the last completed replay or turn, turn is the builder of the turn
	// that is running right now (nil when idle). Reading the snapshot never
	// touches mu, which is what lets a phone paint the chat mid-turn.
	histMu  sync.Mutex
	hist    []protocol.Message
	histSeq int
	turn    *Builder

	// sigMu guards the transcript disk-signature tracking (phase 8): the
	// bridge must tell "the desktop app just wrote" apart from "we just
	// wrote". acpSyncedSig is the (mtimeMs,size) of transcript.jsonl at the
	// last ACP session/load; bridgeSig is the same pair at the last
	// bridge-owned turn; hasHistory marks a snapshot that came from a real
	// replay.
	//
	// v1.3.1 splits the read side off: transcriptSyncedSig is the stamp of
	// the file the TranscriptReader has already pushed to the phone, and
	// pushedRev/pushedResets are its revision cursor. The two are maintained
	// apart on purpose — a read that never touched ACP must not make the send
	// boundary believe the worker is fresh, and a send must not silence the
	// watcher for changes it never delivered.
	//
	// Review fix 4 separates the cursors by audience: pushedRev/
	// pushedResets/transcriptSyncedSig are the BROADCAST cursor — they
	// advance only on paths that actually hand the delta to subscribers
	// (syncTranscript behind RefreshIfExternalChanged, whose every caller
	// emits a hub history_sync, and reconcileAfterTurn, whose rows the
	// turn already streamed live). Plain HTTP history reads
	// (transcriptHistory) serve one reader and must never advance them,
	// or the first reader steals the update from all other subscribers.
	// The TranscriptReader's own offset is the cache cursor and still
	// advances on any read, keeping repeat fetches cheap.
	sigMu               sync.Mutex
	acpSyncedSig        transcriptSig
	hasHistory          bool
	transcriptSyncedSig transcriptSig
	pushedRev           uint64
	pushedResets        uint64
	bridgeSig           transcriptSig
	lastBridgeWriteAt   time.Time

	// turnFlush is the bridge turn whose lines the host had not written to the
	// transcript when the turn ended (it flushes asynchronously). The turn is
	// already on the phone — it streamed live — so when its rows finally land
	// the reader's increment must be absorbed, not pushed as a second copy,
	// and the reader's (authoritative) timeline then replaces the snapshot.
	// Guarded by sigMu, which every cursor decision already takes.
	turnFlush *turnFlushExpectation

	// configWarmed is set once a background ACP replay has tried to fill this
	// session's config axes: with a transcript on disk the reader serves the
	// timeline, so nothing else would ever learn them.
	configWarmed atomic.Bool

	// promptIssued is set by the Prompt path once the current turn's
	// session/prompt has actually been issued. It gates
	// markBridgeWrite: a turn that failed before issuing must not stamp
	// whatever is on disk — including unchecked external writes — as
	// bridge-synced. Atomic because the deferred mark runs after the
	// wire lock is released, next to a following Prompt's reset.
	promptIssued atomic.Bool
}

// transcriptSig is transcript.jsonl's identity at one instant.
type transcriptSig struct {
	mtimeMs int64
	size    int64
	valid   bool
}

// acpSyncedSnapshot is the ACP side's "the worker's memory matches this
// disk state" pair, read by the send boundary and the HistoryQuery fallback.
func (s *sessionState) acpSyncedSnapshot() (transcriptSig, bool) {
	s.sigMu.Lock()
	defer s.sigMu.Unlock()
	return s.acpSyncedSig, s.hasHistory
}

func (s *sessionState) recordAcpSynced(sig transcriptSig, hasHistory bool) {
	s.sigMu.Lock()
	s.acpSyncedSig = sig
	if hasHistory {
		s.hasHistory = true
	}
	s.sigMu.Unlock()
}

// transcriptSnapshot is the read side's "already delivered to the phone"
// state: the file stamp and the reader revision cursor.
func (s *sessionState) transcriptSnapshot() (transcriptSig, uint64, uint64) {
	s.sigMu.Lock()
	defer s.sigMu.Unlock()
	return s.transcriptSyncedSig, s.pushedRev, s.pushedResets
}

// recordTranscriptSynced advances the BROADCAST cursor after a delta was
// actually handed to subscribers. HTTP history reads must not call it:
// one reader seeing the rows proves nothing about the other subscribers.
func (s *sessionState) recordTranscriptSynced(sig transcriptSig, rev, resets uint64) {
	s.sigMu.Lock()
	s.transcriptSyncedSig = sig
	if rev > s.pushedRev {
		s.pushedRev = rev
	}
	s.pushedResets = resets
	s.sigMu.Unlock()
}

func (s *sessionState) recordBridgeWrite(sig transcriptSig) {
	s.sigMu.Lock()
	s.bridgeSig = sig
	s.acpSyncedSig = sig
	s.hasHistory = true
	s.lastBridgeWriteAt = time.Now()
	s.sigMu.Unlock()
}

func (s *sessionState) bridgeSigSnapshot() transcriptSig {
	s.sigMu.Lock()
	defer s.sigMu.Unlock()
	return s.bridgeSig
}

func (s *sessionState) lastBridgeWriteMs() int64 {
	s.sigMu.Lock()
	defer s.sigMu.Unlock()
	if s.lastBridgeWriteAt.IsZero() {
		return 0
	}
	return s.lastBridgeWriteAt.UnixMilli()
}

func (s *sessionState) key() string { return string(s.source) + "|" + s.cid }

// getClient/setClient guard the attached connection pointer. Cancel reads
// it without the wire lock, so it cannot go through bare s.client.
func (s *sessionState) getClient() *conn {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return s.client
}

func (s *sessionState) setClient(c *conn) {
	s.metaMu.Lock()
	s.client = c
	s.metaMu.Unlock()
}

// enqueueSteer appends to the next-turn queue without touching the wire
// lock. popSteer/clearSteers are its partners; all three take queueMu only.
func (s *sessionState) enqueueSteer(text string) {
	s.queueMu.Lock()
	s.queue = append(s.queue, text)
	s.queueMu.Unlock()
}

func (s *sessionState) popSteer() (string, bool) {
	s.queueMu.Lock()
	defer s.queueMu.Unlock()
	if len(s.queue) == 0 {
		return "", false
	}
	text := s.queue[0]
	s.queue = s.queue[1:]
	return text, true
}

func (s *sessionState) clearSteers() {
	s.queueMu.Lock()
	s.queue = nil
	s.queueMu.Unlock()
}

func (s *sessionState) queueLen() int {
	s.queueMu.Lock()
	defer s.queueMu.Unlock()
	return len(s.queue)
}

// turnReg is one accepted-but-unfinished send (audit A08). state moves
// preparing -> running -> (deleted at finish); cancelled may be set from
// either state by Cancel. startedAt is when it registered, which is what the
// phone's "running tasks" card shows. Guarded by turnMu.
type turnReg struct {
	state     string // "preparing" | "running"
	cancelled bool
	cancelFn  context.CancelFunc
	startedAt time.Time
}

func (s *sessionState) refreshBusyLocked() {
	active := false
	for _, r := range s.turns {
		if !r.cancelled {
			active = true
			break
		}
	}
	s.busy.Store(active)
}

func (s *sessionState) registerTurnLocked() (uint64, *turnReg) {
	if s.turns == nil {
		s.turns = map[uint64]*turnReg{}
	}
	s.nextTurn++
	id := s.nextTurn
	r := &turnReg{state: "preparing", startedAt: time.Now()}
	s.turns[id] = r
	s.refreshBusyLocked()
	return id, r
}

// RegisterPreparing records a send synchronously (audit A08) so a cancel
// arriving during async preparation lands on a known registration. The
// id is handed back to PromptTurn / AbandonPreparing.
func (m *Manager) RegisterPreparing(src protocol.Source, cid string) uint64 {
	s := m.session(src, cid)
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	id, _ := s.registerTurnLocked()
	return id
}

// AbandonPreparing drops a registration whose preparation failed before
// PromptTurn could run (e.g. attachment loading). No turn_done is owed:
// nothing was ever started.
func (m *Manager) AbandonPreparing(src protocol.Source, cid string, id uint64) {
	s := m.lookupSession(src, cid)
	if s == nil {
		return
	}
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	delete(s.turns, id)
	s.refreshBusyLocked()
}

func (s *sessionState) turnByID(id uint64) *turnReg {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	return s.turns[id]
}

func (s *sessionState) turnCancelled(id uint64) bool {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	r := s.turns[id]
	return r != nil && r.cancelled
}

func (s *sessionState) claimTurn(id uint64) bool {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	return s.claimTurnLocked(id)
}

// claimTurnLocked transitions a preparing registration to running unless
// it was cancelled; caller holds turnMu.
func (s *sessionState) claimTurnLocked(id uint64) bool {
	r := s.turns[id]
	if r == nil || r.cancelled {
		return false
	}
	r.state = "running"
	s.refreshBusyLocked()
	return true
}

func (s *sessionState) finishTurnReg(id uint64) {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	delete(s.turns, id)
	s.refreshBusyLocked()
}

// cancelTurns marks every live registration cancelled (audit A08) and
// invokes their context cancellers. Registrations made AFTER this call
// (the next user send) are unaffected.
func (s *sessionState) cancelTurns() {
	s.turnMu.Lock()
	var fns []context.CancelFunc
	for _, r := range s.turns {
		r.cancelled = true
		if r.cancelFn != nil {
			fns = append(fns, r.cancelFn)
		}
	}
	s.refreshBusyLocked()
	s.turnMu.Unlock()
	for _, fn := range fns {
		fn()
	}
}

func (s *sessionState) hasLiveTurn() bool {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	for _, r := range s.turns {
		if !r.cancelled {
			return true
		}
	}
	return false
}

// runningSince is the earliest registration time among this session's live
// (non-cancelled) turns: the "this session started working at" the phone's
// running-tasks card shows. ok is false when nothing is running.
func (s *sessionState) runningSince() (time.Time, bool) {
	s.turnMu.Lock()
	defer s.turnMu.Unlock()
	var earliest time.Time
	found := false
	for _, r := range s.turns {
		if r.cancelled {
			continue
		}
		if !found || r.startedAt.Before(earliest) {
			earliest = r.startedAt
			found = true
		}
	}
	return earliest, found
}

func (s *sessionState) cfgSnapshot() protocol.SessionConfig {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return s.cfg
}

func (s *sessionState) setCfg(cfg protocol.SessionConfig) {
	s.metaMu.Lock()
	s.cfg = cfg
	s.metaMu.Unlock()
}

func (s *sessionState) titleSnapshot() string {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return s.title
}

func (s *sessionState) setTitle(t string) {
	if t == "" {
		return
	}
	s.metaMu.Lock()
	s.title = t
	s.metaMu.Unlock()
}

func (s *sessionState) cwdSnapshot() string {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return s.cwd
}

func (s *sessionState) setCWD(dir string) {
	s.metaMu.Lock()
	s.cwd = dir
	s.metaMu.Unlock()
}

// ---------------------------------------------------------------------------
// transcript snapshot
// ---------------------------------------------------------------------------

// commitHistory replaces the snapshot with a full session/load replay.
// The cache owns its data: it copies the slice, so neither the caller's
// later reuse of its array nor pageHistory's filtering can rewrite the
// cached timeline.
func (s *sessionState) commitHistory(msgs []protocol.Message) {
	owned := make([]protocol.Message, len(msgs))
	copy(owned, msgs)
	s.histMu.Lock()
	s.hist = owned
	s.histSeq = len(owned)
	s.histMu.Unlock()
	for i := len(msgs) - 1; i >= 0; i-- {
		if msgs[i].Role == protocol.RoleAssistant && msgs[i].AtMs > 0 {
			s.metaMu.Lock()
			if msgs[i].AtMs > s.lastAssistantMs {
				s.lastAssistantMs = msgs[i].AtMs
			}
			s.metaMu.Unlock()
			break
		}
	}
}

// lastAssistantAt is the newest finished-reply time, 0 when none is known.
func (s *sessionState) lastAssistantAt() int64 {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return s.lastAssistantMs
}

// beginTurn registers the builder of a turn about to be sent, numbered after
// the snapshot so that message ids stay unique across turns (the phone deletes
// duplicates by id when it merges a reload into a live stream).
//
// The agent does not echo the prompt back as user_message_chunk during
// session/prompt, so the turn seeds that line itself: a phone that opens the
// page mid-turn gets the question along with the answer so far.
// seqBase is where this turn's numbering starts. With a transcript on disk it
// is the READER's total (see Manager.turnSeqBase), so a message the turn
// streams live and the same message the reader decodes from the file carry the
// same Seq and ID — without that, the phone holds two copies of every turn
// (one under the builder's numbers, one under the reader's) or, worse, merges
// them by Seq and shows one message's text under another's position.
func (s *sessionState) beginTurn(prompt, clientMessageID string, emit Emitter, seqBase int) *Builder {
	s.histMu.Lock()
	defer s.histMu.Unlock()
	if seqBase < s.histSeq {
		seqBase = s.histSeq
	}
	b := newBuilderAt(s.source, s.cid, true, emit, seqBase)
	b.UserTextWithClientID(prompt, clientMessageID)
	s.turn = b
	return b
}

// turnSeqBase is the Seq a bridge turn's first message takes: one past
// everything the session already has, whichever channel knows it.
//
// s.histSeq alone is not enough. A transcript session's history is served from
// the reader and never committed to s.hist, so a turn started right after a
// phone opened a 100-message chat would have numbered itself from 1 — the live
// frames and the file's rows would then disagree about which message sits at
// which Seq.
func (m *Manager) turnSeqBase(s *sessionState) int {
	s.histMu.Lock()
	base := s.histSeq
	s.histMu.Unlock()
	if !m.HasTranscript(s.source, s.cid) {
		return base
	}
	if tl, err := m.readerFor(s.source, s.cid).timeline(); err == nil && int(tl.TotalSeq) > base {
		return int(tl.TotalSeq)
	}
	return base
}

// endTurn folds a finished turn into the snapshot, so that the next turn's
// mid-turn history carries every earlier turn instead of nothing.
// discardTurn drops a builder whose prompt was suppressed at the gate
// (audit A08): the seeded user line never reaches the snapshot.
func (s *sessionState) discardTurn(b *Builder) {
	s.histMu.Lock()
	if s.turn == b {
		s.turn = nil
	}
	s.histMu.Unlock()
}

func (m *Manager) endTurn(s *sessionState, b *Builder) {
	msgs := b.Messages()
	s.histMu.Lock()
	if s.turn == b {
		s.turn = nil
	}
	prefix := append([]protocol.Message(nil), s.hist...)
	s.histMu.Unlock()
	// With a transcript on disk the reader owns this session's numbering, and
	// it fills each picture in as it decodes the row that carries it. The
	// endTurn re-scan exists only for the ACP-owned case; running it here as
	// well would spend ~360ms unmarshalling the whole 17.7k-line file (audit
	// S7) to attach images the very next read will overwrite.
	hasTranscript := m.HasTranscript(s.source, s.cid)
	if len(msgs) > 0 {
		// Enrich the combined timeline before it becomes the snapshot
		// (audit A12): the hot fast-path serves this snapshot forever,
		// so a bridge turn's own pictures must be attached now — the
		// transcript scan happens outside histMu, and the combined
		// order keeps repeated-text alignment exact.
		combined := append(prefix, msgs...)
		if !hasTranscript {
			combined = m.enrichUserImages(s.source, s.cid, combined)
		}
		s.histMu.Lock()
		s.hist = combined
		s.histSeq = len(combined)
		s.histMu.Unlock()
	}
	for i := len(msgs) - 1; i >= 0; i-- {
		if msgs[i].Role == protocol.RoleAssistant {
			s.metaMu.Lock()
			s.lastAssistantMs = time.Now().UnixMilli()
			s.metaMu.Unlock()
			break
		}
	}
	// v1.3.1: the turn just wrote its own lines to the transcript. Consume
	// them now so the reader neither re-pushes them as external nor keeps a
	// second numbering scheme alive next to the one it will serve. minComplete
	// is what a complete timeline must hold: everything that was there before
	// the turn, plus the turn's own messages.
	m.reconcileAfterTurn(s, len(prefix)+len(msgs), len(msgs), hasTranscript)
}

// snapshot is the session as it stands: the last complete transcript plus the
// words the running turn has produced so far. It never blocks on the wire lock.
func (s *sessionState) snapshot() []protocol.Message {
	s.histMu.Lock()
	defer s.histMu.Unlock()
	out := make([]protocol.Message, 0, len(s.hist)+8)
	out = append(out, s.hist...)
	if s.turn != nil {
		// Lock order is histMu -> Builder.mu everywhere; endTurn takes them in
		// the same order, so this cannot deadlock. SnapshotMessages, not
		// Messages: reading history mid-turn must not flush (and thereby
		// renumber) the message still streaming.
		out = append(out, s.turn.SnapshotMessages()...)
	}
	return out
}

// pendingReply is the one answer a phone can give a pending card. Exactly
// one shape is meaningful per card kind:
//
//	permission / native-permission question: OptionID ("" = cancelled)
//	native elicitation question:             Content (nil + Cancel = cancelled)
type pendingReply struct {
	OptionID string
	Content  map[string]any
	Cancel   bool
}

type pendingItem struct {
	ID        string
	Kind      string // "permission" | "question"
	Source    protocol.Source
	CID       string
	Perm      protocol.PermissionRequest
	Q         protocol.Question
	Reply     chan pendingReply
	CreatedAt time.Time
	Orphan    bool // restored from disk after a restart: no live ACP request

	// Elicit is set only for a native elicitation/create card: the form
	// items behind Q.Items, index-aligned with them, so a phone answer can
	// be translated back into const tokens ("q1" -> "1", multi -> ["1","2"]).
	Elicit []elicitationItem
	// OptionNative maps a phone-facing question option id to the native
	// session/request_permission optionId, for cards that arrived over
	// that channel with arg-parsed questions. Absent = identity.
	OptionNative map[string]string
}

// Manager is the ACP facade the HTTP server talks to.
type Manager struct {
	opts Options

	mu      sync.Mutex
	sources map[protocol.Source]*sourceState
	sess    map[string]*sessionState
	pending map[string]*pendingItem
	cat     protocol.SessionConfig

	approval *approvalPolicy

	// meta is the phone's pin / alias / archive table (v1.5.0, F5). It has
	// its own mutex, so the list merge never takes m.mu.
	meta *sessionMetaStore

	closed   atomic.Bool
	stop     chan struct{}
	stopOnce sync.Once

	// trs is the v1.3.1 read channel: one warm TranscriptReader per session.
	// Lazily built because Options.GenDir may be empty in unit tests.
	trs     *TranscriptStore
	trsOnce sync.Once
	// warm marks sessions whose real config is being fetched in the
	// background, so one cold page-open cannot spawn a second replay.
	warm map[string]bool
}

// transcripts returns the read-channel store, creating it on first use.
func (m *Manager) transcripts() *TranscriptStore {
	m.trsOnce.Do(func() { m.trs = NewTranscriptStore() })
	return m.trs
}

// NewManager builds a manager. Call Start to enable idle reclaim.
func NewManager(opts Options) *Manager {
	if opts.IdleTimeout <= 0 {
		opts.IdleTimeout = 10 * time.Minute
	}
	if opts.Logger == nil {
		opts.Logger = log.New(os.Stderr, "acp ", log.LstdFlags)
	}
	m := &Manager{
		opts:     opts,
		sources:  map[protocol.Source]*sourceState{},
		sess:     map[string]*sessionState{},
		pending:  map[string]*pendingItem{},
		stop:     make(chan struct{}),
		approval: newApprovalPolicy(opts.GenDir, opts.ApprovalPolicy, opts.SkipPermissions, opts.Logger),
		meta:     newSessionMetaStore(opts.StateDir),
	}
	m.loadCatalog()
	m.loadPending()
	m.meta.load()
	return m
}

// SetSink installs the frame consumer (the WebSocket hub).
func (m *Manager) SetSink(sink Emitter) {
	m.mu.Lock()
	m.opts.Sink = sink
	m.mu.Unlock()
}

// Start kicks off idle reclaim.
func (m *Manager) Start() {
	go func() {
		t := time.NewTicker(30 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-m.stop:
				return
			case <-t.C:
				m.reclaim()
			}
		}
	}()
}

// Close kills every child process.
func (m *Manager) Close() {
	m.closed.Store(true)
	m.stopOnce.Do(func() { close(m.stop) })
	m.mu.Lock()
	sources := make([]*sourceState, 0, len(m.sources))
	for _, ss := range m.sources {
		sources = append(sources, ss)
	}
	m.mu.Unlock()
	clients := make([]*conn, 0, len(sources))
	for _, ss := range sources {
		ss.bootMu.Lock()
		if ss.client != nil {
			clients = append(clients, ss.client)
			ss.client = nil
		}
		ss.bootMu.Unlock()
	}
	for _, c := range clients {
		c.close()
	}
}

func (m *Manager) emit(f protocol.ServerFrame) {
	if f.AtMs == 0 {
		f.AtMs = time.Now().UnixMilli()
	}
	m.mu.Lock()
	sink := m.opts.Sink
	m.mu.Unlock()
	if sink != nil {
		sink(f)
	}
}

// emitSessionConfig pushes one session's fresh config axes to its
// subscribers (v1.4.1, fix 6.2). The phone merges rather than replaces, so
// an empty axis here can never blank a value it already knows.
func (m *Manager) emitSessionConfig(src protocol.Source, cid string, cfg protocol.SessionConfig) {
	if cfgEmpty(cfg) {
		return
	}
	cp := cfg
	m.emit(protocol.ServerFrame{Type: protocol.ServerSessionConfig, Source: src, CID: cid, Config: &cp})
}

// ConfigSnapshot reports a session's known config axes without touching
// ACP, for the subscribe-time session_config replay. ok=false when the
// bridge knows nothing about the session (never opened since start).
func (m *Manager) ConfigSnapshot(src protocol.Source, cid string) (protocol.SessionConfig, bool) {
	s := m.lookupSession(src, cid)
	if s == nil {
		return protocol.SessionConfig{}, false
	}
	cfg := s.cfgSnapshot()
	if cfgEmpty(cfg) {
		return cfg, false
	}
	return cfg, true
}

func (m *Manager) emitError(src protocol.Source, cid string, err error) {
	m.emit(protocol.ServerFrame{Type: protocol.ServerError, Source: src, CID: cid, Error: friendly(err)})
}

func friendly(err error) string {
	if err == nil {
		return ""
	}
	var rpcErr *RPCError
	if errors.As(err, &rpcErr) {
		return fmt.Sprintf("agent 返回错误 %d：%s", rpcErr.Code, rpcErr.Message)
	}
	return err.Error()
}

func (m *Manager) sourceState(src protocol.Source) *sourceState {
	m.mu.Lock()
	defer m.mu.Unlock()
	ss := m.sources[src]
	if ss == nil {
		ss = &sourceState{source: src}
		m.sources[src] = ss
	}
	return ss
}

// client returns a live connection for src, starting one if needed.
func (m *Manager) client(ctx context.Context, src protocol.Source) (*conn, error) {
	if m.closed.Load() {
		return nil, ErrClosed
	}
	ss := m.sourceState(src)
	ss.bootMu.Lock()
	defer ss.bootMu.Unlock()

	if ss.client != nil && ss.client.alive() {
		ss.lastUsed = time.Now()
		return ss.client, nil
	}
	if ss.client != nil {
		ss.client.close()
		ss.client = nil
	}

	args := src.ACPArgs()
	if m.opts.SkipPermissions {
		// Explicit opt-out: let the agent itself skip its permission prompts.
		args = append(args, "--dangerously-skip-permissions")
	}
	c, err := startConn(connConfig{
		Exe:    m.opts.Exe,
		Args:   args,
		Env:    m.opts.Env,
		Logger: m.opts.Logger,
	})
	if err != nil {
		ss.available = false
		ss.reason = classifyStartError(err, "")
		ss.checkedAt = time.Now()
		return nil, errors.New(ss.reason)
	}
	c.onRequest = m.requestHandler(src)

	initCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()
	if _, err := c.initialize(initCtx); err != nil {
		stderr := c.Stderr()
		c.close()
		ss.available = false
		ss.reason = classifyStartError(err, stderr)
		ss.checkedAt = time.Now()
		return nil, errors.New(ss.reason)
	}

	ss.client = c
	ss.available = true
	ss.reason = ""
	ss.checkedAt = time.Now()
	ss.lastUsed = time.Now()
	m.opts.Logger.Printf("acp: %s source up (%s)", src, strings.Join(args, " "))
	return c, nil
}

// classifyStartError turns a process/initialize failure into the Chinese line
// the phone shows. The `--app-data-dir` case means the installed agy is too old,
// so its only hint is to upgrade — there is no second data source to fall back
// to any more.
func classifyStartError(err error, stderr string) string {
	blob := strings.ToLower(err.Error() + " " + stderr)
	switch {
	case errors.Is(err, os.ErrNotExist) || strings.Contains(blob, "executable file not found") ||
		strings.Contains(blob, "cannot find the file"):
		return "找不到 agy 可执行文件，请确认已安装 Antigravity CLI"
	case strings.Contains(blob, "app-data-dir") || strings.Contains(blob, "flag provided but not defined") ||
		strings.Contains(blob, "unknown flag"):
		return "当前 agy 版本不支持 --app-data-dir，桌面端数据源不可用，请升级 agy"
	case errors.Is(err, ErrAuthRequired) || strings.Contains(blob, "authentication required"):
		return ErrAuthRequired.Error()
	case errors.Is(err, context.DeadlineExceeded):
		return "agy acp 启动超时（45 秒内未完成握手）"
	default:
		msg := friendly(err)
		if s := strings.TrimSpace(stderr); s != "" {
			msg += "（" + truncate(s, 300) + "）"
		}
		return "agy acp 启动失败：" + msg
	}
}

// Availability reports the last known state of every source, probing a source
// that has not been checked in the last minute. Desktop is the only source, so
// the result always holds exactly one entry.
func (m *Manager) Availability(ctx context.Context) []protocol.SourceInfo {
	out := make([]protocol.SourceInfo, 0, 1)
	for _, src := range []protocol.Source{protocol.SourceDesktop} {
		ss := m.sourceState(src)
		ss.bootMu.Lock()
		live := ss.client != nil && ss.client.alive()
		fresh := time.Since(ss.checkedAt) < time.Minute
		available, reason := ss.available, ss.reason
		ss.bootMu.Unlock()

		if !live && !fresh {
			pctx, cancel := context.WithTimeout(ctx, 45*time.Second)
			_, _ = m.client(pctx, src)
			cancel()
			ss.bootMu.Lock()
			available, reason = ss.available, ss.reason
			ss.bootMu.Unlock()
		}
		out = append(out, protocol.SourceInfo{Source: src, Available: available, Unavailable: reason})
	}
	return out
}

// Catalog returns the Gemini catalog the agent advertises.
//
// On a cold bridge nothing has reported one yet, and the phone needs the model
// picker before it opens any session, so the first call replays the newest
// existing desktop session (session/load is read-only and also warms that
// process). Later calls answer from the cached catalog.
func (m *Manager) Catalog(ctx context.Context) ([]protocol.ModelOption, []protocol.ConfigOption, []protocol.ConfigOption) {
	models, levels, modes := m.catalogSnapshot()
	if len(models) > 0 {
		return models, levels, modes
	}
	for _, src := range []protocol.Source{protocol.SourceDesktop} {
		if !m.sourceLikelyAvailable(src) {
			continue
		}
		list, err := m.List(ctx, src)
		if err != nil || len(list) == 0 {
			continue
		}
		if _, err := m.History(ctx, src, list[0].CID); err != nil {
			m.opts.Logger.Printf("acp: catalog warm-up via %s failed: %v", src, err)
			continue
		}
		if models, levels, modes = m.catalogSnapshot(); len(models) > 0 {
			return models, levels, modes
		}
	}
	return models, levels, modes
}

func (m *Manager) catalogSnapshot() ([]protocol.ModelOption, []protocol.ConfigOption, []protocol.ConfigOption) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.cat.Models, m.cat.ThoughtLevels, m.cat.Modes
}

// sourceLikelyAvailable avoids spawning a second process for a source that
// already failed its handshake.
func (m *Manager) sourceLikelyAvailable(src protocol.Source) bool {
	ss := m.sourceState(src)
	ss.bootMu.Lock()
	defer ss.bootMu.Unlock()
	if ss.client != nil && ss.client.alive() {
		return true
	}
	if ss.checkedAt.IsZero() {
		return true // never probed: let the caller try
	}
	return ss.available || time.Since(ss.checkedAt) > time.Minute
}

// catalogPath is where the learned Gemini catalog is persisted, so a
// restarted bridge answers the model picker from its first millisecond
// instead of waiting for a session/load (v1.4.1, fix 6.2). It holds only
// the public option lists — no credentials, no session state.
func (m *Manager) catalogPath() string {
	if m.opts.StateDir == "" {
		return ""
	}
	return filepath.Join(m.opts.StateDir, "catalog.json")
}

// rememberCatalog keeps the newest non-empty catalog for /meta and persists
// it (atomically) for the next bridge start.
func (m *Manager) rememberCatalog(cfg protocol.SessionConfig) {
	if len(cfg.Models) == 0 && len(cfg.Modes) == 0 {
		return
	}
	m.mu.Lock()
	if len(cfg.Models) > 0 {
		m.cat.Models = cfg.Models
	}
	if len(cfg.ThoughtLevels) > 0 {
		m.cat.ThoughtLevels = cfg.ThoughtLevels
	}
	if len(cfg.Modes) > 0 {
		m.cat.Modes = cfg.Modes
	}
	snapshot := m.cat
	m.mu.Unlock()
	m.persistCatalog(snapshot)
}

func (m *Manager) persistCatalog(cfg protocol.SessionConfig) {
	path := m.catalogPath()
	if path == "" {
		return
	}
	b, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return
	}
	tmp := path + ".tmp"
	if err := os.MkdirAll(m.opts.StateDir, 0o755); err != nil {
		return
	}
	if err := os.WriteFile(tmp, b, 0o644); err != nil {
		return
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
	}
}

// loadCatalog restores the persisted catalog at startup. A missing or
// corrupt file is simply "no catalog yet" — the next rememberCatalog
// rewrites it.
func (m *Manager) loadCatalog() {
	path := m.catalogPath()
	if path == "" {
		return
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return
	}
	var cfg protocol.SessionConfig
	if json.Unmarshal(b, &cfg) != nil {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(cfg.Models) > 0 {
		m.cat.Models = cfg.Models
	}
	if len(cfg.ThoughtLevels) > 0 {
		m.cat.ThoughtLevels = cfg.ThoughtLevels
	}
	if len(cfg.Modes) > 0 {
		m.cat.Modes = cfg.Modes
	}
}

func (m *Manager) session(src protocol.Source, cid string) *sessionState {
	key := string(src) + "|" + cid
	m.mu.Lock()
	defer m.mu.Unlock()
	s := m.sess[key]
	if s == nil {
		s = &sessionState{source: src, cid: cid}
		m.sess[key] = s
	}
	return s
}

func (m *Manager) lookupSession(src protocol.Source, cid string) *sessionState {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.sess[string(src)+"|"+cid]
}

// ---------------------------------------------------------------------------
// session lifecycle
// ---------------------------------------------------------------------------

// New starts a session and returns its id plus the Gemini-only config.
func (m *Manager) New(ctx context.Context, src protocol.Source, cwd, model string) (protocol.CreateSessionResponse, error) {
	out := protocol.CreateSessionResponse{Source: src}
	c, err := m.client(ctx, src)
	if err != nil {
		return out, err
	}
	dir, err := usableDir(cwd)
	if err != nil {
		return out, err
	}
	raw, err := c.call(ctx, "session/new", map[string]any{"cwd": dir, "mcpServers": []any{}})
	if err != nil {
		m.markUnavailable(src, err)
		return out, err
	}
	var res sessionResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return out, fmt.Errorf("session/new 返回无法解析: %w", err)
	}
	if res.SessionID == "" {
		return out, errors.New("session/new 没有返回 sessionId")
	}
	cfg := toConfig(res)

	s := m.session(src, res.SessionID)
	s.setCWD(dir)
	s.mu.Lock()
	s.setCfg(cfg)
	s.setClient(c)
	s.lastUsed = time.Now()
	s.mu.Unlock()

	if model != "" {
		cfg2, err := m.setConfigLocked(ctx, c, s, protocol.SessionConfigRequest{Model: &model})
		if err != nil {
			m.opts.Logger.Printf("acp: 新会话设置模型失败: %v", err)
		} else {
			cfg = cfg2
		}
	}
	m.rememberCatalog(cfg)
	out.CID = res.SessionID
	out.CWD = dir
	out.Config = cfg
	return out, nil
}

// List returns the agent's session list enriched with pending flags. If the
// agent cannot answer, the brain directory is scanned instead.
func (m *Manager) List(ctx context.Context, src protocol.Source) ([]protocol.SessionSummary, error) {
	out := []protocol.SessionSummary{}
	c, err := m.client(ctx, src)
	if err == nil {
		raw, callErr := c.call(ctx, "session/list", map[string]any{})
		if callErr == nil {
			var res sessionListResult
			if json.Unmarshal(raw, &res) == nil {
				for _, s := range res.Sessions {
					if s.SessionID == "" {
						continue
					}
					out = append(out, protocol.SessionSummary{
						CID:             s.SessionID,
						Source:          src,
						Title:           firstNonEmpty(s.Title, shortTitle(s.SessionID)),
						CWD:             NormalizeHostCWD(s.CWD),
						UpdatedMs:       parseRFC3339(s.UpdatedAt),
						Pending:         m.hasPending(src, s.SessionID),
						LastAssistantAt: m.lastAssistantOf(src, s.SessionID),
					})
				}
				return m.applySessionMeta(out), nil
			}
		}
	}
	fallback, ferr := m.listFromBrain(src)
	if ferr != nil {
		if err != nil {
			return m.applySessionMeta(out), err
		}
		return out, ferr
	}
	return m.applySessionMeta(fallback), nil
}

// NormalizeHostCWD turns URI-style Windows paths reported by ACP
// ("/C:/Users/foo" or "\C:\Users\foo") into valid host paths ("C:\Users\foo"
// on Windows) while leaving POSIX paths ("/home/foo") untouched.
func NormalizeHostCWD(raw string) string {
	dir := strings.TrimSpace(raw)
	if len(dir) >= 3 && (dir[0] == '/' || dir[0] == '\\') &&
		((dir[1] >= 'A' && dir[1] <= 'Z') || (dir[1] >= 'a' && dir[1] <= 'z')) &&
		dir[2] == ':' {
		dir = dir[1:]
	}
	if dir == "" {
		return ""
	}
	return filepath.Clean(dir)
}

// listFromBrain is the offline fallback: newest transcript wins.
func (m *Manager) listFromBrain(src protocol.Source) ([]protocol.SessionSummary, error) {
	root := filepath.Join(m.opts.GenDir, src.DirName(), "brain")
	ents, err := os.ReadDir(root)
	if err != nil {
		return nil, fmt.Errorf("读取会话目录失败: %w", err)
	}
	out := []protocol.SessionSummary{}
	for _, e := range ents {
		if !e.IsDir() {
			continue
		}
		cid := e.Name()
		if !isUUID(cid) {
			continue
		}
		st, err := os.Stat(filepath.Join(root, cid, ".system_generated", "logs", "transcript.jsonl"))
		var ms int64
		if err == nil {
			ms = st.ModTime().UnixMilli()
		} else if info, err2 := e.Info(); err2 == nil {
			ms = info.ModTime().UnixMilli()
		}
		out = append(out, protocol.SessionSummary{
			CID: cid, Source: src, Title: shortTitle(cid), UpdatedMs: ms,
			Pending:         m.hasPending(src, cid),
			LastAssistantAt: m.lastAssistantOf(src, cid),
		})
	}
	return out, nil
}

// lastAssistantOf is the known finished-reply time of a session, 0 when the
// bridge has not seen one finish (it must not invent one from mtimes).
func (m *Manager) lastAssistantOf(src protocol.Source, cid string) int64 {
	if s := m.lookupSession(src, cid); s != nil {
		return s.lastAssistantAt()
	}
	return 0
}

// LastAssistantAt exposes lastAssistantOf to the WS layer (phase 8).
func (m *Manager) LastAssistantAt(src protocol.Source, cid string) int64 {
	return m.lastAssistantOf(src, cid)
}

// LastBridgeWriteAt is when the bridge last finished its own turn on this
// session (ms, 0 = never): the scanner uses it to stay quiet about writes
// the phone itself caused.
func (m *Manager) LastBridgeWriteAt(src protocol.Source, cid string) int64 {
	if s := m.lookupSession(src, cid); s != nil {
		return s.lastBridgeWriteMs()
	}
	return 0
}

// transcriptPath is the read-only transcript of one session.
func (m *Manager) transcriptPath(src protocol.Source, cid string) string {
	return filepath.Join(m.transcriptLogDir(src, cid), transcriptCompactFile)
}

// transcriptLogDir is the directory holding transcript_full.jsonl and
// transcript.jsonl for one session.
func (m *Manager) transcriptLogDir(src protocol.Source, cid string) string {
	return filepath.Join(m.opts.GenDir, src.DirName(), "brain", cid,
		".system_generated", "logs")
}

// fullTranscriptPath is the untruncated transcript (preferred when present).
func (m *Manager) fullTranscriptPath(src protocol.Source, cid string) string {
	return filepath.Join(m.transcriptLogDir(src, cid), transcriptFullFile)
}

// readerFor returns the session's warm reader. It never touches ACP, so a
// history read costs one stat plus the appended bytes.
func (m *Manager) readerFor(src protocol.Source, cid string) *transcriptReader {
	return m.transcripts().get(src, cid, m.transcriptLogDir(src, cid), m.brainDir(src, cid))
}

// HasTranscript reports whether the session has a transcript on disk — the
// condition that makes the reader, not ACP, the timeline authority.
func (m *Manager) HasTranscript(src protocol.Source, cid string) bool {
	if !isUUID(cid) || m.opts.GenDir == "" {
		return false
	}
	for _, path := range []string{m.fullTranscriptPath(src, cid), m.transcriptPath(src, cid)} {
		if st, err := os.Stat(path); err == nil && st.Mode().IsRegular() {
			return true
		}
	}
	return false
}

// TimelineVersion names the numbering that produced this session's Seq: the
// transcript reader when the file exists, else the legacy ACP replay.
func (m *Manager) TimelineVersion(src protocol.Source, cid string) int {
	if m.HasTranscript(src, cid) {
		return protocol.TimelineVersionTranscript
	}
	return 0
}

// currentSig stats the transcript once; callers compare it with the tracked
// signature to decide whether the desktop app wrote behind the bridge's back.
//
// It stats the SAME file the reader follows (full preferred, compact as the
// fallback), so "the disk moved" means one thing whichever channel asks. Both
// files are written in lockstep by the host, so the stamp stays equivalent.
func (m *Manager) currentSig(src protocol.Source, cid string) (transcriptSig, error) {
	st, err := os.Stat(m.fullTranscriptPath(src, cid))
	if err != nil {
		if st, err = os.Stat(m.transcriptPath(src, cid)); err != nil {
			return transcriptSig{}, err
		}
	}
	return transcriptSig{mtimeMs: st.ModTime().UnixMilli(), size: st.Size(), valid: true}, nil
}

// markSyncedFromDisk records the CURRENT disk signature as synced. Load
// paths call the pre-load variant (recordAcpSynced with the signature taken
// before the replay) instead, so a write landing mid-replay is still seen
// as external by the next poll.
func (m *Manager) markSyncedFromDisk(src protocol.Source, cid string, s *sessionState) {
	sig, err := m.currentSig(src, cid)
	if err != nil {
		s.recordAcpSynced(transcriptSig{}, true)
		return
	}
	s.recordAcpSynced(sig, true)
}

// markBridgeWrite refreshes both signatures to the disk as it stands right
// after a bridge-owned turn, so the phone's own writes are never mistaken
// for desktop-side external activity. Caller must hold s.mu and have set
// s.promptIssued: a turn that never issued its prompt (client start or
// attach/reload failed) leaves the signatures untouched, so an external
// change that is still unreconciled stays visible as external instead of
// being stamped "ours".
func (m *Manager) markBridgeWrite(src protocol.Source, cid string, s *sessionState) {
	if !s.promptIssued.Load() {
		return
	}
	sig, err := m.currentSig(src, cid)
	if err != nil {
		s.recordBridgeWrite(transcriptSig{})
		return
	}
	s.recordBridgeWrite(sig)
}

// closeWorker asks the agent to drop its cached worker for this session
// (session/close answers in ~6ms on the real agent) and forgets the
// attachment, so the next session/load replays from disk instead of the
// worker's stale memory. Caller must hold s.mu. The error is returned so
// send-boundary callers can fail explicitly; best-effort callers may
// ignore it.
func (m *Manager) closeWorker(ctx context.Context, c *conn, s *sessionState) error {
	if c == nil {
		return nil
	}
	cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	_, err := c.call(cctx, "session/close", map[string]any{"sessionId": s.cid})
	cancel()
	if err != nil {
		return fmt.Errorf("session/close: %w", err)
	}
	s.setClient(nil)
	return nil
}

// externalChangedFor reports (under no lock) whether the disk signature has
// moved past what this session last delivered. Busy turns and never-loaded
// sessions never count as externally changed.
//
// With a transcript on disk the comparison is against the READ cursor, not the
// ACP one: the reader is what pushes frames now, so a change it has already
// sent is not news even though no session/load has happened.
func (m *Manager) externalChangedFor(s *sessionState) bool {
	if s.busy.Load() {
		return false
	}
	if m.HasTranscript(s.source, s.cid) {
		cur, err := m.currentSig(s.source, s.cid)
		if err != nil {
			return false
		}
		sig, _, _ := s.transcriptSnapshot()
		return !sig.valid || cur != sig
	}
	synced, has := s.acpSyncedSnapshot()
	if !has {
		return false
	}
	cur, err := m.currentSig(s.source, s.cid)
	if err != nil {
		return false
	}
	return cur != synced
}

// externalChangedForSend is the serialization-boundary variant: it runs
// inside attach, under s.mu, immediately before a prompt is issued — at
// which point busy is THIS turn's own flag and must not suppress the
// check. (Prompt sets busy before attach; the watcher-facing
// externalChangedFor deliberately keeps the busy skip so a poll never
// disturbs a running turn.) Same evidence rules, minus the busy gate.
func (m *Manager) externalChangedForSend(s *sessionState) bool {
	synced, has := s.acpSyncedSnapshot()
	if !has {
		return false
	}
	cur, err := m.currentSig(s.source, s.cid)
	if err != nil {
		return false
	}
	return cur != synced
}

// ExternalChanged is the cheap stat-only check the WS watcher polls.
//
// It creates the session state on demand: a phone that subscribes without
// having opened the chat yet (a reconnect straight into the page) must not be
// silently unwatched until some other call happens to touch the session.
func (m *Manager) ExternalChanged(src protocol.Source, cid string) bool {
	return m.externalChangedFor(m.session(src, cid))
}

// ExternalActiveRecently reports whether the desktop app wrote to this
// transcript inside the window and that write is not the bridge's own:
// recent mtime, a signature that differs from the last bridge-owned write,
// and no bridge turn running.
func (m *Manager) ExternalActiveRecently(src protocol.Source, cid string, window time.Duration) bool {
	cur, err := m.currentSig(src, cid)
	if err != nil || !cur.valid {
		return false
	}
	mtime := time.UnixMilli(cur.mtimeMs)
	if time.Since(mtime) > window {
		return false
	}
	s := m.lookupSession(src, cid)
	if s == nil {
		return true
	}
	if s.busy.Load() {
		return false
	}
	if bs := s.bridgeSigSnapshot(); bs.valid && bs == cur {
		return false
	}
	return true
}

// snapshotTotalSeq is the newest Seq in the session snapshot (0 when empty).
func (s *sessionState) snapshotTotalSeq() int64 {
	var total int64
	for _, msg := range s.snapshot() {
		if msg.Seq > total {
			total = msg.Seq
		}
	}
	return total
}

// RefreshIfExternalChanged delivers whatever the desktop app wrote behind the
// bridge's back.
//
// v1.3.1: when the session has a transcript on disk, this is a stat plus the
// appended bytes decoded by the TranscriptReader — no session/close, no
// session/load replay, and the returned slice carries messages that were
// UPDATED IN PLACE (a tool finishing) as well as appended ones. That path is
// what turns a 3.6s reload into a sub-millisecond read.
//
// Only a session with no transcript falls back to the ACP replay, which now
// refuses to stamp the disk as synced unless session/close succeeded.
func (m *Manager) RefreshIfExternalChanged(ctx context.Context, src protocol.Source, cid string) (added []protocol.Message, totalSeq int64, lastAssistantAt int64, changed, stale bool, err error) {
	if !isUUID(cid) {
		return nil, 0, 0, false, false, errors.New("会话 id 必须是 UUID")
	}
	s := m.session(src, cid)
	if s.busy.Load() {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, false, nil
	}
	if m.HasTranscript(src, cid) {
		added, total, last, changed, stale, terr := m.syncTranscript(s)
		if terr == nil {
			return added, total, last, changed, stale, nil
		}
		// The file exists but cannot be read this instant (locked by a
		// rewrite, permissions). The ACP replay is the remaining source, and
		// the poison fixes below apply to it; a hard error here would just
		// stall the watcher, which retries on the next tick anyway.
		m.opts.Logger.Printf("acp: transcript read for %s/%s failed, using ACP: %v", src, cid, terr)
	}
	added, totalSeq, lastAssistantAt, changed, err = m.refreshViaACP(ctx, src, cid)
	// An ACP replay is never "stale baseline": its Seq restart at 1 for every
	// message, so the caller compares it by content, not by cursor.
	return added, totalSeq, lastAssistantAt, changed, false, err
}

// refreshViaACP is the pre-v1.3.1 refresh: close the cached worker, replay the
// session from disk, and push the messages past the snapshot. It is only the
// fallback now, but it is the path that must never poison the synced
// signature.
func (m *Manager) refreshViaACP(ctx context.Context, src protocol.Source, cid string) (added []protocol.Message, totalSeq int64, lastAssistantAt int64, changed bool, err error) {
	s := m.session(src, cid)
	if s.busy.Load() {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	cur, serr := m.currentSig(src, cid)
	if serr != nil {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	synced, has := s.acpSyncedSnapshot()
	if has && cur == synced {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	if !s.mu.TryLock() {
		// A turn or a replay owns the wire right now; the next poll retries.
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	defer s.mu.Unlock()
	// Re-check under the lock: another refresher may have just synced.
	cur, serr = m.currentSig(src, cid)
	if serr != nil {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	synced, has = s.acpSyncedSnapshot()
	if has && cur == synced {
		return nil, s.snapshotTotalSeq(), s.lastAssistantAt(), false, nil
	}
	prevSeq := s.snapshotTotalSeq()
	prevTail := tailSummary(s.snapshot())

	// v1.3.1 poison fix: a failed session/close means the worker still holds
	// the stale memory the replay would read from. Stamping the disk as
	// synced in that case is the v1.2.0 permanent-miss bug — the transcript
	// signature said "already synced" forever, so every later read reproduced
	// a snapshot that was missing the reply. Fail the poll instead; the next
	// tick retries the whole refresh.
	if c := s.getClient(); c != nil && c.alive() && has {
		if err := m.closeWorker(ctx, c, s); err != nil {
			return nil, prevSeq, s.lastAssistantAt(), false, err
		}
	}
	c, cerr := m.client(ctx, src)
	if cerr != nil {
		return nil, prevSeq, s.lastAssistantAt(), false, cerr
	}
	dir, _ := usableDir(s.cwdSnapshot())
	b := NewBuilder(src, cid, false, nil)
	c.setHook(cid, func(raw json.RawMessage) { m.consumeUpdate(s, b, raw) })
	defer c.setHook(cid, nil)
	raw, lerr := c.call(ctx, "session/load", map[string]any{
		"sessionId": cid, "cwd": dir, "mcpServers": []any{},
	})
	if lerr != nil {
		m.markUnavailable(src, lerr)
		return nil, prevSeq, s.lastAssistantAt(), false, lerr
	}
	var res sessionResult
	if jerr := json.Unmarshal(raw, &res); jerr != nil {
		return nil, prevSeq, s.lastAssistantAt(), false, fmt.Errorf("session/load 返回无法解析: %w", jerr)
	}
	msgs := b.Messages()
	msgs = m.enrichUserImages(src, cid, msgs)
	s.setClient(c)
	s.lastUsed = time.Now()
	s.commitHistory(msgs)
	s.recordAcpSynced(cur, true)
	if cfg := toConfig(res); len(cfg.Models) > 0 || len(cfg.Modes) > 0 || cfg.Model != "" {
		s.setCfg(cfg)
		m.rememberCatalog(cfg)
	}
	var total int64
	hasNewAssistant := false
	for _, msg := range msgs {
		if msg.Seq > prevSeq {
			added = append(added, msg)
			if msg.Role == protocol.RoleAssistant {
				hasNewAssistant = true
			}
		}
		if msg.Seq > total {
			total = msg.Seq
		}
	}
	// A replay can also rewrite the tail in place without adding a Seq: an
	// ACP worker that stopped mid-tool records the same last message with a
	// finished status and its output. Comparing the tail summary catches that
	// where "msg.Seq > prevSeq" alone would report "nothing changed" and the
	// phone would keep the stale card forever.
	if len(added) == 0 && len(msgs) > 0 {
		if next := tailSummary(msgs); next != "" && next != prevTail {
			added = []protocol.Message{msgs[len(msgs)-1]}
		}
	}
	// ACP session/load replays do not carry per-message timestamps (AtMs == 0);
	// advance lastAssistantMs from the real transcript mtime when an external
	// assistant reply landed so unread markers light up accurately.
	if hasNewAssistant && cur.valid && cur.mtimeMs > s.lastAssistantAt() {
		s.metaMu.Lock()
		if cur.mtimeMs > s.lastAssistantMs {
			s.lastAssistantMs = cur.mtimeMs
		}
		s.metaMu.Unlock()
	}
	return added, total, s.lastAssistantAt(), true, nil
}

// tailSummary fingerprints the newest message's mutable parts. A replay that
// changes nothing cannot change it; one that rewrote the last card in place
// always does.
func tailSummary(msgs []protocol.Message) string {
	if len(msgs) == 0 {
		return ""
	}
	m := msgs[len(msgs)-1]
	status := ""
	if m.Tool != nil {
		status = m.Tool.Status
	}
	return m.ID + "\x1f" + m.Text + "\x1f" + m.Thought + "\x1f" + status
}

// syncTranscript is the v1.3.1 read path behind RefreshIfExternalChanged: one
// stat, the appended lines, and the messages whose revision moved.
func (m *Manager) syncTranscript(s *sessionState) (added []protocol.Message, totalSeq int64, lastAssistantAt int64, changed, stale bool, err error) {
	r := m.readerFor(s.source, s.cid)
	_, rev, resets := s.transcriptSnapshot()
	delta, serr := r.syncDelta(rev, resets)
	if serr != nil {
		if errors.Is(serr, errNoTranscript) {
			return nil, 0, s.lastAssistantAt(), false, false, nil
		}
		return nil, 0, s.lastAssistantAt(), false, false, serr
	}
	// The file is the newest truth for the checklist too: an update_steps the
	// desktop app ran lands here even when no phone was watching. setSteps is
	// change-gated, so a tick that carries the same list is a no-op.
	if len(delta.Steps) > 0 {
		s.setSteps(delta.Steps)
	}
	// A bridge turn that landed after the host flushed it (see
	// turnFlushExpectation): its rows are already on the phone, so they are
	// absorbed here instead of being pushed a second time, and the reader's
	// authoritative timeline replaces the live snapshot.
	if exp := s.turnFlushSnapshot(); exp != nil {
		if delta.Changed {
			kept, absorbed := exp.absorb(delta.Messages)
			if absorbed {
				if tl, terr := r.timeline(); terr == nil {
					// commitHistory also adopts the reader's numbering, so
					// every later read and the next turn agree on it.
					s.commitHistory(tl.Messages)
					s.noteAssistantAt(tl.LastAssistantAt)
				}
				s.clearTurnFlush(exp)
				delta.Messages = kept
				delta.Changed = len(kept) > 0 || delta.Reset
			} else if exp.expired() {
				// The host never wrote the turn (a crash mid-flush). Let the
				// increment through: a duplicate bubble beats a read channel
				// that never advances again.
				s.clearTurnFlush(exp)
			} else {
				// Still waiting for the host. Report nothing AND do not move
				// the cursor, so the rows are still "new" when they land.
				return nil, delta.TotalSeq, s.lastAssistantAt(), false, false, nil
			}
		} else {
			if exp.expired() {
				s.clearTurnFlush(exp)
			}
			return nil, delta.TotalSeq, s.lastAssistantAt(), false, false, nil
		}
	}
	// The stamp advances even when nothing new was produced: a rewrite that
	// yielded identical content must not look external forever.
	s.recordTranscriptSynced(r.stamp(), delta.Rev, delta.Resets)
	if !delta.Changed {
		return nil, delta.TotalSeq, s.lastAssistantAt(), false, false, nil
	}
	if delta.LastAssistantAt > 0 {
		s.noteAssistantAt(delta.LastAssistantAt)
	}
	return delta.Messages, delta.TotalSeq, s.lastAssistantAt(), true, delta.Reset, nil
}

// setSteps replaces the session's step list and reports whether anything
// changed, which is what decides whether a steps_update frame is worth
// sending.
//
// nil and the empty list both mean "no information": the protocol only ever
// carries a full, non-empty list (update_steps rewrites it, plan publishes
// it), so an empty update must not wipe a real checklist the phone is
// showing.
func (s *sessionState) setSteps(steps []protocol.TodoStep) bool {
	if steps == nil {
		return false
	}
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	if sameSteps(s.steps, steps) {
		return false
	}
	s.steps = append([]protocol.TodoStep{}, steps...)
	return true
}

// stepsSnapshot copies the session's step list for a frame or a response.
func (s *sessionState) stepsSnapshot() []protocol.TodoStep {
	s.metaMu.Lock()
	defer s.metaMu.Unlock()
	return cloneSteps(s.steps)
}

// applySteps stores a new checklist and broadcasts it when it moved.
func (m *Manager) applySteps(s *sessionState, steps []protocol.TodoStep) {
	if !s.setSteps(steps) {
		return
	}
	m.emit(protocol.ServerFrame{
		Type:   protocol.ServerStepsUpdate,
		Source: s.source,
		CID:    s.cid,
		Steps:  s.stepsSnapshot(),
	})
}

// Steps is the read side the server needs: the newest checklist known for a
// session, whether it arrived live over ACP or is still sitting on disk.
// A phone that subscribes before it ever fetched history gets the list from
// the transcript reader, warmed by a stat plus the appended bytes.
func (m *Manager) Steps(src protocol.Source, cid string) []protocol.TodoStep {
	if !isUUID(cid) {
		return nil
	}
	s := m.session(src, cid)
	if steps := s.stepsSnapshot(); steps != nil {
		return steps
	}
	if m.HasTranscript(src, cid) {
		if steps := m.readerFor(src, cid).stepsSnapshot(); steps != nil {
			s.setSteps(steps)
			return steps
		}
	}
	return nil
}

// noteAssistantAt advances the newest-reply marker monotonically.
func (s *sessionState) noteAssistantAt(ms int64) {
	if ms <= 0 {
		return
	}
	s.metaMu.Lock()
	if ms > s.lastAssistantMs {
		s.lastAssistantMs = ms
	}
	s.metaMu.Unlock()
}

// reconcileAfterTurn re-reads the transcript right after a bridge-owned turn
// and adopts the reader's timeline as the snapshot.
//
// The turn just wrote its own lines to the file; without this the reader would
// treat them as external on the next poll and push a SECOND copy of the reply
// under transcript numbering, on top of the one the phone already streamed.
// Adopting the reader's messages here keeps one numbering for both channels —
// the turn's live frames and every later read agree.
//
// minComplete is how many messages the snapshot must hold for this turn to be
// fully represented (the previous snapshot plus the turn's own count, computed
// by the caller BEFORE the turn was folded in). v1.3.1's first cut compared
// the reader's length against whatever the snapshot happened to hold at that
// moment — which is already the merged snapshot — so a reader that had not yet
// seen this turn could still look "complete" whenever the snapshot had been
// behind the reader's own timeline, and the whole turn then vanished from the
// snapshot while the cursor moved past it.
//
// needImages says the caller skipped enrichUserImages because a transcript
// reader exists; it is honoured only on the path where the reader's timeline
// was NOT adopted.
func (m *Manager) reconcileAfterTurn(s *sessionState, minComplete, turnCount int, needImages bool) {
	if !m.HasTranscript(s.source, s.cid) {
		return
	}
	r := m.readerFor(s.source, s.cid)
	tl, err := r.timeline()
	if err != nil {
		return
	}
	if len(tl.Messages) >= minComplete && len(tl.Messages) > 0 {
		s.commitHistory(tl.Messages)
		s.noteAssistantAt(tl.LastAssistantAt)
		s.clearTurnFlush(nil)
		s.recordTranscriptSynced(r.stamp(), tl.Rev, tl.ResetCount)
		return
	}
	// The host has not written this turn's rows yet (it flushes asynchronously
	// and can trail the reply). Keep the live snapshot — losing the turn here is
	// exactly the bug — and remember what to absorb when the rows appear, so
	// the reader's later increment is not pushed as a second copy.
	s.histMu.Lock()
	live := append([]protocol.Message(nil), s.hist...)
	s.histMu.Unlock()
	if needImages {
		if enriched := m.enrichUserImages(s.source, s.cid, live); len(enriched) == len(live) {
			s.histMu.Lock()
			s.hist = enriched
			s.histMu.Unlock()
		}
	}
	s.setTurnFlush(newTurnFlush(tl.TotalSeq, snapshotTail(live, turnCount)))
	s.recordTranscriptSynced(r.stamp(), tl.Rev, tl.ResetCount)
	s.noteAssistantAt(tl.LastAssistantAt)
}

// turnFlushGrace bounds how long a bridge turn waits for the host to write its
// own rows. Two seconds is ~8 watcher ticks: a host that has not flushed by
// then is not going to, and the read channel must not stall behind it.
const turnFlushGrace = 2 * time.Second

// turnFlushExpectation is the fingerprint of a bridge turn whose transcript
// rows had not landed when the turn ended.
//
// It only ever matters for a few milliseconds — the host writes the rows as
// the turn closes — but when it does matter the alternative is a duplicate
// bubble (the same reply once from the live stream, once from the file under a
// different Seq).
type turnFlushExpectation struct {
	baseSeq int64
	// want is how many rows the turn produced. It is the whole match when the
	// turn left no text to fingerprint (a tool-only turn): those rows carry no
	// verbatim string both channels agree on, so the first `want` rows past
	// baseSeq are the turn by construction.
	want     int
	keys     []turnFlushKey
	deadline time.Time
}

// turnFlushKey fingerprints one message well enough to recognise it in the
// reader's timeline. Text and thought are verbatim in both channels; a tool
// card is matched by role alone because the two channels word its title
// differently (ACP sends one, the reader derives one from the args).
type turnFlushKey struct {
	role  protocol.Role
	value string
}

func newTurnFlush(baseSeq int64, msgs []protocol.Message) *turnFlushExpectation {
	exp := &turnFlushExpectation{baseSeq: baseSeq, want: len(msgs), deadline: time.Now().Add(turnFlushGrace)}
	for _, m := range msgs {
		switch {
		case m.Role == protocol.RoleTool && m.Tool != nil:
			exp.keys = append(exp.keys, turnFlushKey{role: m.Role})
		case m.Role == protocol.RoleThought:
			if v := strings.TrimSpace(m.Thought); v != "" {
				exp.keys = append(exp.keys, turnFlushKey{role: m.Role, value: v})
			}
		case m.Role == protocol.RoleUser || m.Role == protocol.RoleAssistant:
			if v := strings.TrimSpace(m.Text); v != "" {
				exp.keys = append(exp.keys, turnFlushKey{role: m.Role, value: v})
			}
		}
	}
	if len(exp.keys) == 0 && exp.want == 0 {
		return nil
	}
	return exp
}

// snapshotTail returns the newest minComplete messages of live — the part the
// turn itself produced on top of the snapshot it started from.
func snapshotTail(live []protocol.Message, minComplete int) []protocol.Message {
	if minComplete <= 0 || minComplete > len(live) {
		return live
	}
	return live[len(live)-minComplete:]
}

func (exp *turnFlushExpectation) expired() bool { return time.Now().After(exp.deadline) }

// absorb splits one increment into "rows that are this turn (already on the
// phone)" and "rows that are actually new". absorbed is true only when every
// expected row was found in order, which is what proves the reader caught up.
func (exp *turnFlushExpectation) absorb(msgs []protocol.Message) (kept []protocol.Message, absorbed bool) {
	if len(exp.keys) == 0 {
		// No text to fingerprint: the first `want` rows past the baseline are
		// this turn's (the host appends a turn in one go).
		next := 0
		kept = make([]protocol.Message, 0, len(msgs))
		for _, m := range msgs {
			if next < exp.want && m.Seq > exp.baseSeq {
				next++
				continue
			}
			kept = append(kept, m)
		}
		return kept, next == exp.want
	}
	next := 0
	kept = make([]protocol.Message, 0, len(msgs))
	for _, m := range msgs {
		if next < len(exp.keys) && m.Seq > exp.baseSeq && exp.matches(exp.keys[next], m) {
			next++
			continue
		}
		kept = append(kept, m)
	}
	return kept, next == len(exp.keys)
}

func (exp *turnFlushExpectation) matches(k turnFlushKey, m protocol.Message) bool {
	if m.Role != k.role {
		return false
	}
	if k.value == "" {
		return m.Tool != nil || m.Diff != nil // role-only: a tool card
	}
	if m.Role == protocol.RoleThought {
		return strings.TrimSpace(m.Thought) == k.value
	}
	return strings.TrimSpace(m.Text) == k.value
}

// setTurnFlush installs (or clears) the pending-turn fingerprint.
func (s *sessionState) setTurnFlush(exp *turnFlushExpectation) {
	s.sigMu.Lock()
	s.turnFlush = exp
	s.sigMu.Unlock()
}

// clearTurnFlush removes exp, but only if it is still the installed one: a
// later turn's expectation must never be dropped by an older turn's cleanup.
func (s *sessionState) clearTurnFlush(exp *turnFlushExpectation) {
	s.sigMu.Lock()
	if exp == nil || s.turnFlush == exp {
		s.turnFlush = nil
	}
	s.sigMu.Unlock()
}

func (s *sessionState) turnFlushSnapshot() *turnFlushExpectation {
	s.sigMu.Lock()
	defer s.sigMu.Unlock()
	return s.turnFlush
}

// transcriptHistory serves a full history fetch from the reader.
//
// ok is false only when the session has no transcript after all (the file
// vanished between HasTranscript and the read), which sends the caller down
// the ACP fallback.
func (m *Manager) transcriptHistory(src protocol.Source, cid string, s *sessionState, q HistoryQuery) (protocol.HistoryResponse, bool) {
	out := protocol.HistoryResponse{
		Source: src, CID: cid, Messages: []protocol.Message{},
		TimelineVersion: protocol.TimelineVersionTranscript,
	}
	r := m.readerFor(src, cid)
	tl, err := r.timeline()
	if err != nil {
		if !errors.Is(err, errNoTranscript) {
			m.opts.Logger.Printf("acp: transcript read for %s/%s failed: %v", src, cid, err)
		}
		return out, false
	}
	out.Messages = tl.Messages
	if out.Messages == nil {
		out.Messages = []protocol.Message{}
	}
	// The transcript is the authoritative checklist source (the desktop app
	// writes it even when the bridge is not attached), so a history read
	// refreshes the session's copy before serving it.
	if tl.Steps != nil {
		s.setSteps(tl.Steps)
		out.Steps = tl.Steps
	} else {
		// The file carries no checklist — which is not permission to erase one
		// that arrived live over ACP a moment ago (a plan update can reach the
		// phone before the host has written its update_steps row). Answering
		// the session's own copy keeps /history consistent with the
		// steps_update frame the socket just sent.
		out.Steps = s.stepsSnapshot()
	}
	// Running reports whether THIS bridge owns a live ACP streaming turn (matching
	// the ACP HistoryQuery branches below). Folding DesktopBusy into Running would
	// trap the phone on a permanent "Thinking..." spinner + stop button (the desktop
	// app never emits a bridge turn_done) and flip the send button to ClientSteer,
	// bypassing the Phase-10 2A desktop-busy prompt queue.
	out.Running = s.busy.Load()
	out.Title = s.titleSnapshot()
	out.CWD = s.cwdSnapshot()
	cfg := s.cfgSnapshot()
	needWarm := cfgEmpty(cfg)
	backfilled := false
	if cfg.Model == "" && tl.LastModel != "" {
		// Cold bridge (v1.4.1, fix 6.2): the transcript's newest
		// PLANNER_RESPONSE names the model that actually ran this
		// session. Split its base id / thought suffix and answer with
		// them right away instead of an empty placeholder, while the
		// background warm-up below confirms the full axes over ACP.
		if base, thought := splitModelThought(tl.LastModel, m.catalogConfig()); base != "" {
			cfg.Model = base
			if cfg.ThoughtLevel == "" {
				cfg.ThoughtLevel = thought
			}
			backfilled = true
		}
	}
	if cfgEmpty(cfg) {
		// Cold bridge: the model picker must not wait for a session/load, so
		// answer from the catalog learned elsewhere and fill the real axes in
		// the background.
		if fallback := m.catalogConfig(); !cfgEmpty(fallback) {
			cfg = fallback
		}
	} else if len(cfg.Models) == 0 || len(cfg.ThoughtLevels) == 0 || len(cfg.Modes) == 0 {
		// The backfill above (or a warm-up that only learned the axes)
		// can leave the option lists empty: borrow them from the
		// persisted/learned catalog so the picker opens populated.
		fb := m.catalogConfig()
		if len(cfg.Models) == 0 {
			cfg.Models = fb.Models
		}
		if len(cfg.ThoughtLevels) == 0 {
			cfg.ThoughtLevels = fb.ThoughtLevels
		}
		if len(cfg.Modes) == 0 {
			cfg.Modes = fb.Modes
		}
	}
	if backfilled {
		// Persist the completed backfill (axes + borrowed lists) as the
		// session's config, so a subscribe-time replay carries it too.
		s.setCfg(cfg)
	}
	// Backfilling Model/ThoughtLevel from the transcript must not suppress
	// the background ACP warm-up: on a fresh upgrade without catalog.json,
	// or whenever Mode/catalog lists are still missing, warmConfigAsync
	// (guarded by s.configWarmed) fills and broadcasts the full axes.
	if needWarm || len(cfg.Models) == 0 || len(cfg.Modes) == 0 {
		m.warmConfigAsync(src, cid)
	}
	out.Config = ptr(cfg)
	if tl.LastAssistantAt > 0 {
		s.noteAssistantAt(tl.LastAssistantAt)
	}
	pageHistory(&out, q)
	// Review fix 4: an HTTP history read NEVER advances the broadcast
	// cursor. pushedRev/transcriptSyncedSig now mean "already handed to
	// subscribers" (see recordTranscriptSynced), and this response reached
	// exactly one reader — advancing the shared cursor here would steal
	// the delta from every other subscriber (their watcher would see
	// ExternalChanged go quiet and never re-send the rows). The watcher
	// re-delivers the increment idempotently instead: the phone dedupes
	// by seq/id, so a reader that already fetched the tail just updates
	// identical slots. The reader's own file offset still advances inside
	// timeline(), so repeated history fetches stay cheap.
	return out, true
}

// cfgEmpty reports a config that carries no axes at all.
func cfgEmpty(cfg protocol.SessionConfig) bool {
	return cfg.Model == "" && len(cfg.Models) == 0 && len(cfg.Modes) == 0
}

// splitModelThought splits a combined transcript model id such as
// "gemini-4-neon-high" into the config axes the phone picker uses: the
// base model id ("gemini-4-neon") and the thought level ("high"). The
// suffix must be a known thought level (from the catalog, or the built-in
// Gemini set when no catalog is known yet) and the base must stay a
// Gemini id; otherwise the whole id is returned as the model. This is
// exactly the configOptions representation toConfig produces, so a
// backfilled config and a warmed one never disagree about the axes.
func splitModelThought(id string, catalog protocol.SessionConfig) (base, thought string) {
	id = strings.TrimSpace(id)
	if !isGemini(id) {
		return "", ""
	}
	suffixes := make([]string, 0, len(catalog.ThoughtLevels))
	for _, t := range catalog.ThoughtLevels {
		if t.ID != "" {
			suffixes = append(suffixes, t.ID)
		}
	}
	if len(suffixes) == 0 {
		suffixes = []string{"xhigh", "medium", "high", "low", "max"}
	}
	sort.Slice(suffixes, func(i, j int) bool { return len(suffixes[i]) > len(suffixes[j]) })
	lower := strings.ToLower(id)
	for _, suf := range suffixes {
		suf = strings.ToLower(strings.TrimSpace(suf))
		if suf == "" || !strings.HasSuffix(lower, "-"+suf) {
			continue
		}
		b := id[:len(id)-len(suf)-1]
		if isGemini(b) {
			return b, suf
		}
	}
	return id, ""
}

// catalogConfig builds a session config from the cached catalog.
func (m *Manager) catalogConfig() protocol.SessionConfig {
	models, levels, modes := m.catalogSnapshot()
	return protocol.SessionConfig{Models: models, ThoughtLevels: levels, Modes: modes}
}

// warmConfigAsync fetches a session's real config axes through ACP in the
// background, at most once per session, never blocking a reader.
func (m *Manager) warmConfigAsync(src protocol.Source, cid string) {
	s := m.session(src, cid)
	if s.configWarmed.Load() {
		return
	}
	key := string(src) + "|" + cid
	m.mu.Lock()
	if m.warm == nil {
		m.warm = map[string]bool{}
	}
	if m.warm[key] {
		m.mu.Unlock()
		return
	}
	m.warm[key] = true
	m.mu.Unlock()

	go func() {
		defer func() {
			m.mu.Lock()
			delete(m.warm, key)
			m.mu.Unlock()
		}()
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		if cfg, err := m.loadConfigOnly(ctx, src, cid); err != nil {
			m.opts.Logger.Printf("acp: config warm-up for %s/%s skipped: %v", src, cid, err)
		} else if !cfgEmpty(cfg) {
			s.configWarmed.Store(true)
		}
	}()
}

// loadConfigOnly replays one session through ACP purely to learn its config
// axes and warm the worker. It deliberately does NOT commit the replayed
// messages: the transcript reader owns this session's timeline.
func (m *Manager) loadConfigOnly(ctx context.Context, src protocol.Source, cid string) (protocol.SessionConfig, error) {
	s := m.session(src, cid)
	if !s.mu.TryLock() {
		return s.cfgSnapshot(), errors.New("会话正忙，稍后再试")
	}
	defer s.mu.Unlock()
	c, err := m.client(ctx, src)
	if err != nil {
		return s.cfgSnapshot(), err
	}
	preSig, _ := m.currentSig(src, cid)
	dir, _ := usableDir(s.cwdSnapshot())
	b := NewBuilder(src, cid, false, nil)
	c.setHook(cid, func(raw json.RawMessage) { m.consumeUpdate(s, b, raw) })
	defer c.setHook(cid, nil)
	raw, err := c.call(ctx, "session/load", map[string]any{
		"sessionId": cid, "cwd": dir, "mcpServers": []any{},
	})
	if err != nil {
		m.markUnavailable(src, err)
		return s.cfgSnapshot(), err
	}
	var res sessionResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return s.cfgSnapshot(), err
	}
	cfg := toConfig(res)
	s.setClient(c)
	s.lastUsed = time.Now()
	s.setCfg(cfg)
	s.recordAcpSynced(preSig, true)
	m.rememberCatalog(cfg)
	// The warm-up just learned what a cold-opened phone could not see:
	// push it, or that phone keeps the empty placeholders until it
	// happens to reconnect (v1.4.1, fix 6.2).
	m.emitSessionConfig(src, cid, cfg)
	return cfg, nil
}

func shortTitle(cid string) string {
	if len(cid) >= 8 {
		return "Session " + cid[:8]
	}
	return "Session"
}

// History replays a session through ACP session/load.
//
// It must never wait for a running turn: the phone calls this every time the
// chat page opens, and a page that sits on "reading this session…" for a minute
// because the agent happened to be mid-turn is the one thing this endpoint may
// not do. The agent itself answers session/load in milliseconds even while a
// turn runs, so the wait used to come entirely from the bridge holding the
// session's wire lock across session/prompt. Now a turn keeps that lock and
// History, finding it taken, answers from the live snapshot (last transcript
// plus the running turn's output so far) instead of queueing behind it.
// HistoryQuery pages one history fetch: SinceSeq > 0 returns only newer
// messages (incremental sync), BeforeSeq > 0 returns the page ending just
// before it (scroll-up paging), and Limit>0 keeps the tail of the result.
// With nothing set, very long sessions still default to their newest 80.
type HistoryQuery struct {
	SinceSeq  int64
	BeforeSeq int64
	Limit     int
}

// DefaultHistoryTail is how many newest messages an unpaged fetch of a very
// long session returns.
const DefaultHistoryTail = 80

func (m *Manager) History(ctx context.Context, src protocol.Source, cid string) (protocol.HistoryResponse, error) {
	return m.HistoryQuery(ctx, src, cid, HistoryQuery{})
}

func (m *Manager) HistoryQuery(ctx context.Context, src protocol.Source, cid string, q HistoryQuery) (protocol.HistoryResponse, error) {
	out := protocol.HistoryResponse{Source: src, CID: cid, Messages: []protocol.Message{}}
	if !isUUID(cid) {
		return out, errors.New("会话 id 必须是 UUID")
	}
	s := m.session(src, cid)
	// The checklist rides with every history answer, whichever channel builds
	// it. The transcript branch below replaces it with the reader's own copy.
	out.Steps = s.stepsSnapshot()

	// v1.3.1: the transcript reader answers whenever the file exists, because
	// it IS this session's timeline — one stat plus the appended bytes
	// instead of a 3.6s session/load, and the same Seq the sync watcher will
	// continue from. Only a session the host never wrote to disk falls through
	// to the ACP replay below.
	if m.HasTranscript(src, cid) {
		if resp, ok := m.transcriptHistory(src, cid, s, q); ok {
			return resp, nil
		}
	}

	// Phase-8 fast path: nothing changed on disk since the snapshot was
	// synced and the worker is still attached, so the replay the agent
	// would answer from its cache is exactly the snapshot — skip the
	// ~660ms session/load entirely and page the snapshot (<1ms).
	if !s.busy.Load() && s.getClient() != nil {
		if cur, err := m.currentSig(src, cid); err == nil {
			if synced, has := s.acpSyncedSnapshot(); has && cur == synced {
				out.Messages = s.snapshot()
				out.Running = false
				out.Title = s.titleSnapshot()
				out.CWD = s.cwdSnapshot()
				out.Config = ptr(s.cfgSnapshot())
				pageHistory(&out, q)
				return out, nil
			}
		}
	}

	// TryLock rather than Lock: the holder is either a turn or another replay,
	// and in both cases the snapshot is the right answer for a reader.
	if !s.mu.TryLock() {
		out.Running = s.busy.Load()
		out.Messages = s.snapshot()
		pageHistory(&out, q)
		out.Title = s.titleSnapshot()
		out.CWD = s.cwdSnapshot()
		cfg := s.cfgSnapshot()
		out.Config = ptr(cfg)
		// A cold /meta warm-up may land here; the session's own axes are still
		// enough to fill the model picker.
		m.rememberCatalog(cfg)
		return out, nil
	}
	defer s.mu.Unlock()

	c, err := m.client(ctx, src)
	if err != nil {
		return out, err
	}
	// Signature taken BEFORE the replay: a desktop write landing during the
	// load must still differ from syncedSig afterwards, or the watcher
	// would sleep through it. When the disk moved past the snapshot and a
	// worker is attached, close that worker first (~6ms) — a cached worker
	// replays its memory, not the disk.
	preSig, _ := m.currentSig(src, cid)
	if synced, has := s.acpSyncedSnapshot(); has && preSig.valid && preSig != synced && s.getClient() == c {
		m.closeWorker(ctx, c, s)
	}
	dir, _ := usableDir(s.cwdSnapshot())
	b := NewBuilder(src, cid, false, nil)
	c.setHook(cid, func(raw json.RawMessage) { m.consumeUpdate(s, b, raw) })
	defer c.setHook(cid, nil)

	raw, err := c.call(ctx, "session/load", map[string]any{
		"sessionId": cid, "cwd": dir, "mcpServers": []any{},
	})
	if err != nil {
		m.markUnavailable(src, err)
		return out, err
	}
	var res sessionResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return out, fmt.Errorf("session/load 返回无法解析: %w", err)
	}
	msgs := b.Messages()
	msgs = m.enrichUserImages(src, cid, msgs)
	out.Messages = msgs
	out.Running = s.busy.Load()
	out.Config = ptr(toConfig(res))
	out.CWD = s.cwdSnapshot()
	out.Title = s.titleSnapshot()
	s.setClient(c)
	s.lastUsed = time.Now()
	s.commitHistory(msgs)
	s.recordAcpSynced(preSig, true)
	if out.Config != nil {
		s.setCfg(*out.Config)
		m.rememberCatalog(*out.Config)
	}
	pageHistory(&out, q)
	return out, nil
}

// pageHistory stamps TotalSeq and applies the query's cursor/limit to a
// full timeline: since_seq keeps newer-than-cursor messages (a cursor past
// the end falls back to everything), before_seq keeps the page ending just
// before it, and the tail limit keeps the newest of what remains. Long
// unpaged fetches default to the newest DefaultHistoryTail messages.
func pageHistory(out *protocol.HistoryResponse, q HistoryQuery) {
	var total int64
	for _, m := range out.Messages {
		if m.Seq > total {
			total = m.Seq
		}
	}
	out.TotalSeq = total
	msgs := out.Messages
	// Filtering always collects into a fresh slice: msgs may share its
	// backing array with the committed snapshot (the cold-load path
	// commits first, then pages), and compacting via msgs[:0] in place would
	// overwrite cached history for every later query.
	if q.SinceSeq > 0 && q.SinceSeq <= total {
		filtered := make([]protocol.Message, 0, len(msgs))
		for _, m := range msgs {
			if m.Seq > q.SinceSeq {
				filtered = append(filtered, m)
			}
		}
		msgs = filtered
	}
	if q.BeforeSeq > 0 {
		filtered := make([]protocol.Message, 0, len(msgs))
		for _, m := range msgs {
			if m.Seq < q.BeforeSeq {
				filtered = append(filtered, m)
			}
		}
		msgs = filtered
	}
	limit := q.Limit
	if limit <= 0 && q.SinceSeq == 0 && q.BeforeSeq == 0 && len(msgs) > 500 {
		limit = DefaultHistoryTail
	}
	if limit > 0 && len(msgs) > limit {
		msgs = msgs[len(msgs)-limit:]
	}
	out.Messages = msgs
}

func ptr[T any](v T) *T { return &v }

// Config changes model / thought_level / mode on a live session.
func (m *Manager) Config(ctx context.Context, src protocol.Source, cid string, req protocol.SessionConfigRequest) (protocol.SessionConfig, error) {
	c, err := m.client(ctx, src)
	if err != nil {
		return protocol.SessionConfig{}, err
	}
	s := m.session(src, cid)
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := m.attach(ctx, c, s); err != nil {
		return protocol.SessionConfig{}, err
	}
	cfg, err := m.setConfigLocked(ctx, c, s, req)
	if err == nil {
		m.rememberCatalog(cfg)
	}
	return cfg, err
}

func (m *Manager) setConfigLocked(ctx context.Context, c *conn, s *sessionState, req protocol.SessionConfigRequest) (protocol.SessionConfig, error) {
	type change struct{ axis, value string }
	var changes []change
	if req.Model != nil {
		if !isGemini(*req.Model) {
			return s.cfgSnapshot(), fmt.Errorf("只支持 Gemini 系列模型，拒绝切换到 %s", *req.Model)
		}
		changes = append(changes, change{"model", *req.Model})
	}
	if req.ThoughtLevel != nil {
		changes = append(changes, change{"thought_level", *req.ThoughtLevel})
	}
	if req.Mode != nil {
		changes = append(changes, change{"mode", *req.Mode})
	}
	if len(changes) == 0 {
		return s.cfgSnapshot(), nil
	}
	cfg := s.cfgSnapshot()
	for _, ch := range changes {
		raw, err := c.call(ctx, "session/set_config_option", map[string]any{
			"sessionId": s.cid, "configId": ch.axis, "value": ch.value,
		})
		if err != nil {
			return cfg, fmt.Errorf("切换 %s 失败: %w", ch.axis, err)
		}
		var res struct {
			ConfigOptions []configOption `json:"configOptions"`
		}
		if len(raw) > 0 && json.Unmarshal(raw, &res) == nil && len(res.ConfigOptions) > 0 {
			// Merge only the axes the agent echoed back: a partial response
			// must not wipe the model/thought catalog we already know.
			fresh := toConfig(sessionResult{ConfigOptions: res.ConfigOptions})
			if fresh.Model != "" {
				cfg.Model = fresh.Model
			}
			if fresh.ThoughtLevel != "" {
				cfg.ThoughtLevel = fresh.ThoughtLevel
			}
			if fresh.Mode != "" {
				cfg.Mode = fresh.Mode
			}
			if len(fresh.Models) > 0 {
				cfg.Models = fresh.Models
			}
			if len(fresh.ThoughtLevels) > 0 {
				cfg.ThoughtLevels = fresh.ThoughtLevels
			}
			if len(fresh.Modes) > 0 {
				cfg.Modes = fresh.Modes
			}
		}
	}
	// The agent may answer with nothing; trust the requested values then.
	if req.ThoughtLevel != nil {
		cfg.ThoughtLevel = firstNonEmpty(cfg.ThoughtLevel, *req.ThoughtLevel)
	}
	if req.Mode != nil {
		cfg.Mode = firstNonEmpty(cfg.Mode, *req.Mode)
	}
	s.setCfg(cfg)
	return cfg, nil
}

// attach makes sure the session exists inside this particular process; after a
// crash or idle reclaim that means replaying it with session/load.
func (m *Manager) attach(ctx context.Context, c *conn, s *sessionState) error {
	if s.getClient() == c {
		// Attached, but the desktop app may have moved the disk past this
		// worker's memory. This is the send boundary: reconcile here,
		// before the prompt, regardless of this turn's own busy flag.
		// Close the stale worker and fall through to a fresh replay; a
		// close failure fails the attach (and thus the prompt) rather
		// than silently generating from the stale worker.
		if !m.externalChangedForSend(s) {
			return nil
		}
		if err := m.closeWorker(ctx, c, s); err != nil {
			return err
		}
	}
	preSig, _ := m.currentSig(s.source, s.cid)
	dir, _ := usableDir(s.cwdSnapshot())
	b := NewBuilder(s.source, s.cid, false, nil)
	c.setHook(s.cid, func(raw json.RawMessage) { m.consumeUpdate(s, b, raw) })
	defer c.setHook(s.cid, nil)
	raw, err := c.call(ctx, "session/load", map[string]any{
		"sessionId": s.cid, "cwd": dir, "mcpServers": []any{},
	})
	if err != nil {
		return err
	}
	var res sessionResult
	if json.Unmarshal(raw, &res) == nil {
		s.setCfg(toConfig(res))
	}
	// The replay is the whole session as the agent has it on disk: a fresh
	// process means the snapshot was at best stale, so take this one — unless
	// the session has a transcript, in which case the READER is the numbering
	// authority and the ACP replay must never overwrite its timeline (doing so
	// renumbers the conversation mid-session, which is what makes a live turn
	// and its later history disagree).
	if !m.HasTranscript(s.source, s.cid) {
		s.commitHistory(m.enrichUserImages(s.source, s.cid, b.Messages()))
	}
	s.recordAcpSynced(preSig, true)
	s.setClient(c)
	return nil
}

// ---------------------------------------------------------------------------
// prompt
// ---------------------------------------------------------------------------

// Prompt runs one turn and streams its updates through the sink.
func (m *Manager) Prompt(ctx context.Context, src protocol.Source, cid, text string, images []Image) (string, error) {
	return m.PromptTurn(ctx, src, cid, text, images, m.RegisterPreparing(src, cid), "")
}

// PromptTurn runs a previously registered turn (audit A08). The
// registration already exists — a cancel that arrived during preparation
// has marked it, and runPrompt re-checks before issuing anything.
func (m *Manager) PromptTurn(ctx context.Context, src protocol.Source, cid, text string, images []Image, turnID uint64, clientMessageID string) (string, error) {
	s := m.session(src, cid)
	tctx, cancel := context.WithCancel(ctx)
	defer cancel()
	s.turnMu.Lock()
	if r := s.turns[turnID]; r != nil {
		r.cancelFn = cancel
	}
	s.turnMu.Unlock()
	defer s.finishTurnReg(turnID)
	// Phase 8: whatever this turn lands on disk is OURS — but only once
	// its prompt was actually issued (markBridgeWrite checks).
	defer func() { m.markBridgeWrite(src, cid, s) }()

	s.mu.Lock()
	defer s.mu.Unlock()
	s.promptIssued.Store(false)

	var stop string
	var err error
	for {
		stop, err = m.runPrompt(tctx, s, turnID, clientMessageID, text, images)
		if err != nil {
			return stop, err
		}
		if stop == "cancelled" {
			// A steer queued during wind-down must not revive as a fresh
			// turn after the user pressed stop.
			s.clearSteers()
			return stop, nil
		}
		next, ok := s.popSteer()
		if !ok {
			return stop, nil
		}
		text = next
		images = nil
		clientMessageID = ""
	}
}

func (m *Manager) cancelledTurn(s *sessionState) (string, error) {
	m.emit(protocol.ServerFrame{Type: protocol.ServerTurnDone, Source: s.source, CID: s.cid, StopReason: "cancelled"})
	return "cancelled", nil
}

func (m *Manager) runPrompt(ctx context.Context, s *sessionState, turnID uint64, clientMessageID, text string, images []Image) (string, error) {
	// Cancelled while preparing (before the wire lock, during attachment
	// loading, …): never start the worker or issue the prompt.
	if !s.claimTurn(turnID) {
		return m.cancelledTurn(s)
	}
	c, err := m.client(ctx, s.source)
	if err != nil {
		m.emitError(s.source, s.cid, err)
		return "", err
	}
	if s.turnCancelled(turnID) {
		return m.cancelledTurn(s)
	}
	if err := m.attach(ctx, c, s); err != nil {
		m.emitError(s.source, s.cid, err)
		return "", err
	}
	if s.turnCancelled(turnID) {
		return m.cancelledTurn(s)
	}

	// One builder decides how each attachment reaches the model (v1.5.0):
	// picture → base64 image block, small text file → inline text, PDF or
	// large file → a host path the agent's read_file can open.
	blocks, err := promptBlocks(text, images)
	if err != nil {
		return "", err
	}

	if s.turnCancelled(turnID) {
		return m.cancelledTurn(s)
	}

	// Register the turn before the first byte leaves, so a history request that
	// lands mid-turn already sees this turn's builder.
	m.mu.Lock()
	sink := m.opts.Sink
	m.mu.Unlock()
	b := s.beginTurn(text, clientMessageID, sink, m.turnSeqBase(s))
	suppressed := false
	defer func() {
		if suppressed {
			s.discardTurn(b)
		} else {
			m.endTurn(s, b)
		}
	}()
	c.setHook(s.cid, func(raw json.RawMessage) { m.consumeUpdate(s, b, raw) })
	defer c.setHook(s.cid, nil)

	// Serialization point (A08 round 2): the cancelled check and the
	// write happen atomically under issueMu. promptIssued flips inside
	// admit — only a frame that actually leaves counts as issued.
	raw, err := c.callGated(ctx, &s.issueMu, func() bool {
		if s.turnCancelled(turnID) {
			return false
		}
		s.promptIssued.Store(true)
		return true
	}, "session/prompt", map[string]any{"sessionId": s.cid, "prompt": blocks})
	if errors.Is(err, ErrPromptSuppressed) {
		suppressed = true
		return m.cancelledTurn(s)
	}
	if err != nil {
		if ctx.Err() != nil {
			// The turn was cancelled; the agent still finishes its bookkeeping.
			m.emit(protocol.ServerFrame{Type: protocol.ServerTurnDone, Source: s.source, CID: s.cid, StopReason: "cancelled"})
			return "cancelled", nil
		}
		m.markUnavailable(s.source, err)
		m.emitError(s.source, s.cid, err)
		return "", err
	}
	var res struct {
		StopReason string `json:"stopReason"`
	}
	_ = json.Unmarshal(raw, &res)
	_ = b.Messages() // flush before the terminal frame
	s.lastUsed = time.Now()
	m.emit(protocol.ServerFrame{
		Type: protocol.ServerTurnDone, Source: s.source, CID: s.cid, StopReason: res.StopReason,
	})
	return res.StopReason, nil
}

// Steer delivers extra text: immediately when idle, queued behind the running
// turn otherwise. ACP v1 has no in-turn injection, so a queued steer becomes the
// next turn of the same session instead of interrupting the current one.
func (m *Manager) Steer(ctx context.Context, src protocol.Source, cid, text string) error {
	return m.SteerWithClientID(ctx, src, cid, text, "")
}

// SteerWithClientID is Steer carrying the sending phone's message id;
// it stamps the seeded user message when the steer starts its own turn.
// A steer queued behind a running turn travels as queue text only (the
// phone falls back to text-ordered echo consumption for it).
func (m *Manager) SteerWithClientID(ctx context.Context, src protocol.Source, cid, text string, clientMessageID string) error {
	if strings.TrimSpace(text) == "" {
		return errors.New("steer 内容为空")
	}
	s := m.session(src, cid)
	if s.hasLiveTurn() {
		// Queue under queueMu only: this call must come back at once, not
		// after the running turn releases the wire lock (which it cannot do
		// until this steer is already queued for its loop to pick up).
		// hasLiveTurn (not the busy flag) also catches a prompt that is
		// still preparing on another goroutine.
		s.enqueueSteer(text)
		return nil
	}
	// Register synchronously so a cancel racing this goroutine lands on
	// a known registration instead of missing the turn entirely.
	turnID := m.RegisterPreparing(src, cid)
	go func() {
		if _, err := m.PromptTurn(context.Background(), src, cid, text, nil, turnID, clientMessageID); err != nil {
			m.opts.Logger.Printf("acp: steer prompt failed: %v", err)
		}
	}()
	return nil
}

// Cancel interrupts the running turn. It must land while the turn is still
// running — clearing the steer queue and notifying the agent's own process
// are both done without the wire lock and without starting a process just
// to tell it to stop.
func (m *Manager) Cancel(ctx context.Context, src protocol.Source, cid string) error {
	s := m.lookupSession(src, cid)
	if s == nil {
		return nil
	}
	s.clearSteers()
	// Mark every live registration (preparing or running) cancelled and
	// cancel its context, inside issueMu (audit A08 round 2): the mark
	// is ordered against the prompt write — either the prompt frame was
	// already written (cancel follows it) or it never will be.
	// Registrations after this call are a new turn.
	s.issueMu.Lock()
	s.cancelTurns()
	s.issueMu.Unlock()
	var notifyErr error
	if c := s.getClient(); c != nil && c.alive() {
		notifyErr = c.notify("session/cancel", map[string]any{"sessionId": cid})
	}
	// Cancel every pending approval/question of this session: the turn is over.
	for _, item := range m.pendingFor(src, cid) {
		m.finishPending(item.ID, "")
	}
	return notifyErr
}

// consumeUpdate routes one session/update notification. raw is the notification
// params: {"sessionId": "...", "update": {...}}.
func (m *Manager) consumeUpdate(s *sessionState, b *Builder, raw json.RawMessage) {
	var env struct {
		SessionID string          `json:"sessionId"`
		Update    json.RawMessage `json:"update"`
	}
	if json.Unmarshal(raw, &env) != nil || len(env.Update) == 0 {
		return
	}
	if env.SessionID != "" && env.SessionID != s.cid {
		return // another session's traffic on the same process
	}
	u, ok := decodeUpdate(env.Update)
	if !ok {
		return
	}
	switch u.SessionUpdate {
	case "session_info_update":
		s.setTitle(u.Title)
		return
	case "config_option_update":
		if len(u.ConfigOptions) > 0 {
			fresh := toConfig(sessionResult{ConfigOptions: u.ConfigOptions})
			cfg := s.cfgSnapshot()
			if fresh.Model != "" {
				cfg.Model = fresh.Model
			}
			if fresh.ThoughtLevel != "" {
				cfg.ThoughtLevel = fresh.ThoughtLevel
			}
			if fresh.Mode != "" {
				cfg.Mode = fresh.Mode
			}
			if len(fresh.Models) > 0 {
				cfg.Models = fresh.Models
			}
			if len(fresh.ThoughtLevels) > 0 {
				cfg.ThoughtLevels = fresh.ThoughtLevels
			}
			if len(fresh.Modes) > 0 {
				cfg.Modes = fresh.Modes
			}
			s.setCfg(cfg)
			m.emitSessionConfig(s.source, s.cid, cfg)
		}
		return
	case "current_mode_update":
		if u.CurrentModeID != "" {
			cfg := s.cfgSnapshot()
			cfg.Mode = u.CurrentModeID
			s.setCfg(cfg)
			m.emitSessionConfig(s.source, s.cid, cfg)
		}
		return
	case "plan":
		// The agent's own checklist stream (ACP), a full replacement list. It
		// is not part of the chat timeline, so Apply would ignore it anyway.
		if steps := decodePlanEntries(u.Entries); steps != nil {
			m.applySteps(s, steps)
		}
		return
	case "tool_call", "tool_call_update":
		// The desktop app's update_steps tool call: the same list, on the tool
		// channel. Read it before Apply so the card and the checklist agree,
		// and let Apply below still render the tool card exactly as before.
		if isUpdateStepsTool(u.Name) || isUpdateStepsTool(u.Title) {
			if steps := stepsFromToolArgs(u.Args, u.RawInput); steps != nil {
				m.applySteps(s, steps)
			}
		}
	}
	b.Apply(u)
}

// ---------------------------------------------------------------------------
// permissions & questions
// ---------------------------------------------------------------------------

func (m *Manager) requestHandler(src protocol.Source) func(c *conn, id json.RawMessage, method string, params json.RawMessage) {
	return func(c *conn, id json.RawMessage, method string, params json.RawMessage) {
		if method == "elicitation/create" {
			// The native ask_question channel (Gate 0, v1.4.1): a form
			// question the front process is blocked on.
			m.handleElicitation(src, c, id, params)
			return
		}
		if method != "session/request_permission" {
			m.opts.Logger.Printf("acp: 未处理的 agent 请求 %s", method)
			c.respondError(id, -32601, "agy-bridge 不支持该请求: "+method)
			return
		}
		var p permissionParams
		if err := json.Unmarshal(params, &p); err != nil || p.SessionID == "" {
			c.respondError(id, -32602, "request_permission 参数不合法")
			return
		}

		item := &pendingItem{
			ID:        newID("req"),
			Source:    src,
			CID:       p.SessionID,
			Reply:     make(chan pendingReply, 1),
			CreatedAt: time.Now(),
		}
		opts := make([]protocol.PermissionOption, 0, len(p.Options))
		for _, o := range p.Options {
			opts = append(opts, protocol.PermissionOption{OptionID: o.OptionID, Name: o.Name, Kind: o.Kind})
		}
		tc := toolCallFromShape(toolCallShape{
			ToolCallID: p.ToolCall.ToolCallID,
			Title:      p.ToolCall.Title,
			Kind:       p.ToolCall.Kind,
			Status:     p.ToolCall.Status,
			Name:       p.ToolCall.Name,
			Args:       p.ToolCall.Args,
			RawInput:   p.ToolCall.RawInput,
			Content:    p.ToolCall.Content,
			Locations:  p.ToolCall.Locations,
		})

		paths := collectPaths(tc, p.ToolCall.Locations)
		question := isQuestionTool(p.ToolCall.Kind, p.ToolCall.Name, p.ToolCall.Title)

		// Policy layer: when the desktop would run this without asking, answer
		// the ACP request right here — no pending item, no permission frame.
		// Questions and high-risk commands return Auto=false from decide(), so
		// they still produce a card below.
		decision := m.approval.decide(approvalCandidate{
			Question: question,
			ToolName: firstNonEmpty(p.ToolCall.Name, tc.Title),
			Kind:     p.ToolCall.Kind,
			Title:    tc.Title,
			Command:  tc.Command,
			Paths:    paths,
			Options:  opts,
		})
		if decision.Auto {
			m.opts.Logger.Printf("[auto-approve] %s", autoApproveDetail(
				firstNonEmpty(p.ToolCall.Name, tc.Title),
				firstNonEmpty(tc.Command, tc.Title)))
			c.respond(id, map[string]any{"outcome": map[string]any{"outcome": "selected", "optionId": decision.OptionID}})
			return
		}
		if decision.PolicyAuto {
			// The policy wanted to approve but a safety rule held it back;
			// leave the card up and say why.
			m.opts.Logger.Printf("[approval-withheld] reason=%s %s", decision.Reason, autoApproveDetail(
				firstNonEmpty(p.ToolCall.Name, tc.Title),
				firstNonEmpty(tc.Command, tc.Title)))
		}

		if question {
			item.Kind = "question"
			if q := questionFromPermissionArgs(src, p, tc, item.ID, opts, &item.OptionNative); q != nil {
				item.Q = *q
			} else {
				qopts := make([]protocol.QuestionOption, 0, len(opts))
				for _, o := range opts {
					qopts = append(qopts, protocol.QuestionOption{OptionID: o.OptionID, Label: o.Name})
				}
				item.Q = protocol.Question{
					ID:        item.ID,
					Source:    src,
					SessionID: p.SessionID,
					Header:    firstNonEmpty(tc.Title, "agent 提问"),
					Question:  firstNonEmpty(tc.Output, tc.Title, "请选择"),
					Options:   qopts,
					AtMs:      time.Now().UnixMilli(),
				}
			}
		} else {
			item.Kind = "permission"
			item.Perm = protocol.PermissionRequest{
				ID:        item.ID,
				Source:    src,
				SessionID: p.SessionID,
				ToolName:  firstNonEmpty(p.ToolCall.Name, tc.Title),
				Title:     tc.Title,
				Command:   tc.Command,
				Paths:     paths,
				Options:   opts,
				AtMs:      time.Now().UnixMilli(),
			}
		}

		m.addPending(item)
		if question {
			m.emit(protocol.ServerFrame{Type: protocol.ServerQuestion, Source: src, CID: p.SessionID, Question: &item.Q})
		} else {
			m.emit(protocol.ServerFrame{Type: protocol.ServerPermissionRequest, Source: src, CID: p.SessionID, Permission: &item.Perm})
		}

		go func() {
			select {
			case reply := <-item.Reply:
				if reply.Cancel || reply.OptionID == "" {
					c.respond(id, map[string]any{"outcome": map[string]any{"outcome": "cancelled"}})
					return
				}
				c.respond(id, map[string]any{"outcome": map[string]any{"outcome": "selected", "optionId": reply.OptionID}})
			case <-c.dead:
				// Agent died; nothing to answer any more. Expire the card
				// instead of leaving it pending forever (and persisted):
				// it can never be answered, and the phone must drop it.
				m.expirePending(item)
			case <-time.After(12 * time.Minute):
				c.respond(id, map[string]any{"outcome": map[string]any{"outcome": "cancelled"}})
				m.finishPending(item.ID, "")
			}
		}()
	}
}

// questionFromPermissionArgs builds a question card from a
// session/request_permission whose tool is ask_question: the real questions
// live in the tool args (args.questions, either shape), while the ACP
// options are flat permission buttons. Returns nil when the args carry no
// parseable questions — the caller keeps the flat-options card.
// nativeMap (when non-nil) receives phone option id -> ACP optionId,
// matched by label first and by position second.
func questionFromPermissionArgs(src protocol.Source, p permissionParams, tc *protocol.ToolCall, itemID string, opts []protocol.PermissionOption, nativeMap *map[string]string) *protocol.Question {
	items := parseAskQuestions(p.ToolCall.Args, p.ToolCall.RawInput)
	if len(items) == 0 {
		return nil
	}
	if nativeMap != nil {
		m := make(map[string]string)
		for _, qi := range items {
			for _, o := range qi.Options {
				native := ""
				for _, po := range opts {
					if po.Name == o.Label {
						native = po.OptionID
						break
					}
				}
				if native == "" {
					// Positional fallback: the k-th parsed option of the
					// first question against the k-th ACP option.
					if qi.ID == "0" {
						if idx := matchQuestionOptionIndex(qi.Options, o.OptionID); idx >= 0 && idx < len(opts) {
							native = opts[idx].OptionID
						}
					}
				}
				if native != "" {
					m[o.OptionID] = native
				}
			}
		}
		if len(m) > 0 {
			*nativeMap = m
		}
	}
	q := protocol.Question{
		ID:        itemID,
		Source:    src,
		SessionID: p.SessionID,
		Header:    firstNonEmpty(tc.Title, "agent 提问"),
		Items:     items,
		AtMs:      time.Now().UnixMilli(),
	}
	first := q.Items[0]
	q.Question = first.Question
	q.MultiSelect = first.MultiSelect
	q.Options = first.Options
	q.AllowCustom = first.AllowCustom
	return &q
}

// handleElicitation serves one native elicitation/create request (the
// ask_question channel Gate 0 locked): the front process blocks the tool
// call until the bridge answers with an accept/decline/cancel form result.
// Questions are never auto-approved (approval policy keeps Question=true
// hands-off), so every form becomes a phone card.
func (m *Manager) handleElicitation(src protocol.Source, c *conn, id json.RawMessage, params json.RawMessage) {
	p, err := parseElicitationParams(params)
	if err != nil || p.SessionID == "" {
		m.opts.Logger.Printf("acp: elicitation/create 参数不合法: %v", err)
		c.respondError(id, -32602, "elicitation/create 参数不合法")
		return
	}
	if p.Mode != "" && !strings.EqualFold(p.Mode, "form") {
		// Only form elicitations carry questions; anything else (a URL
		// auth challenge) is declined so the tool call fails soft instead
		// of hanging on a card the phone cannot render.
		m.opts.Logger.Printf("acp: elicitation/create mode=%q 不支持，直接 decline", p.Mode)
		c.respond(id, map[string]any{"action": "decline"})
		return
	}
	items := elicitationItems(p)
	if len(items) == 0 {
		m.opts.Logger.Printf("acp: elicitation/create 无可作答题目（toolCallId=%s），直接 decline", p.ToolCallID)
		c.respond(id, map[string]any{"action": "decline"})
		return
	}
	item := &pendingItem{
		ID:        newID("req"),
		Kind:      "question",
		Source:    src,
		CID:       p.SessionID,
		Reply:     make(chan pendingReply, 1),
		CreatedAt: time.Now(),
		Elicit:    items,
	}
	item.Q = questionFromElicitation(src, p.SessionID, item.ID, p.Message, items, p.Props, item.CreatedAt.UnixMilli())
	m.addPending(item)
	m.emit(protocol.ServerFrame{Type: protocol.ServerQuestion, Source: src, CID: p.SessionID, Question: &item.Q})

	go func() {
		select {
		case reply := <-item.Reply:
			if reply.Cancel {
				c.respond(id, map[string]any{"action": "cancel"})
				return
			}
			content := reply.Content
			if content == nil {
				content = map[string]any{}
			}
			c.respond(id, map[string]any{"action": "accept", "content": content})
		case <-c.dead:
			// Same expiry contract as permission cards: the process is
			// gone, so the card can never be answered — drop it loudly.
			m.expirePending(item)
		case <-time.After(12 * time.Minute):
			c.respond(id, map[string]any{"action": "cancel"})
			m.finishPending(item.ID, "")
		}
	}()
}

func collectPaths(tc *protocol.ToolCall, locs []location) []string {
	var out []string
	if tc != nil && tc.Path != "" {
		out = append(out, tc.Path)
	}
	for _, l := range locs {
		if l.Path != "" && (len(out) == 0 || out[len(out)-1] != l.Path) {
			out = append(out, l.Path)
		}
	}
	return out
}

func isQuestionTool(kind, name, title string) bool {
	k := strings.ToLower(kind)
	n := strings.ToLower(name)
	t := strings.ToLower(title)
	return k == "ask_question" || k == "question" ||
		strings.Contains(n, "ask_question") || strings.Contains(n, "ask_user") ||
		strings.Contains(t, "ask_question")
}

// ResolvePermission answers a permission card.
func (m *Manager) ResolvePermission(src protocol.Source, cid, requestID, optionID string) error {
	item, err := m.takePending(src, cid, requestID)
	if err != nil {
		return err
	}
	if item.Kind != "permission" {
		return errors.New("该请求不是审批卡")
	}
	valid := false
	for _, o := range item.Perm.Options {
		if o.OptionID == optionID {
			valid = true
			break
		}
	}
	if !valid {
		m.addPending(item) // put it back: the card stays on screen
		return fmt.Errorf("未知的选项 %q", optionID)
	}
	m.emit(protocol.ServerFrame{Type: protocol.ServerPermissionResolved, Source: src, CID: cid,
		Permission: &protocol.PermissionRequest{ID: requestID}})
	item.Reply <- pendingReply{OptionID: optionID}
	return nil
}

// ResolveQuestion answers a question card. answers is the legacy
// single-question list (option ids or labels); itemAnswers carries the
// per-question lists of a multi-question card, keyed by item id ("q1", …)
// or by index ("0", "1", …). A value matching no option is accepted as a
// custom answer when the item allows one — it is no longer rejected.
//
// Native elicitation cards are answered with the ACP form result
// {"action":"accept","content":{…}} (Gate 0 verified the shape); native
// permission cards with the selected optionId.
func (m *Manager) ResolveQuestion(src protocol.Source, cid, requestID string, answers []string, itemAnswers map[string][]string) error {
	item, err := m.takePending(src, cid, requestID)
	if err != nil {
		return err
	}
	if item.Kind != "question" {
		m.addPending(item)
		return errors.New("该请求不是提问卡")
	}
	if len(answers) == 0 && len(itemAnswers) == 0 {
		m.addPending(item)
		return errors.New("答案不能为空")
	}

	items := item.Q.Items
	if len(items) == 0 {
		items = []protocol.QuestionItem{{
			ID: "0", Question: item.Q.Question, MultiSelect: item.Q.MultiSelect,
			AllowCustom: item.Q.AllowCustom, Options: item.Q.Options,
		}}
	}
	legacy := len(itemAnswers) == 0
	values := make([][]string, len(items))
	anyValue := false
	for idx, qi := range items {
		var vals []string
		if v, ok := itemAnswers[qi.ID]; ok {
			vals = v
		} else if v, ok := itemAnswers[strconv.Itoa(idx)]; ok {
			vals = v
		} else if legacy && idx == 0 {
			vals = answers
		} else if len(items) == 1 {
			vals = answers
		}
		for _, v := range vals {
			if strings.TrimSpace(v) != "" {
				values[idx] = append(values[idx], v)
				anyValue = true
			}
		}
	}
	if !anyValue {
		m.addPending(item)
		return errors.New("答案不能为空")
	}
	// A client that speaks itemAnswers must answer every question of the
	// card (its UI enforces the same); a legacy client can only answer the
	// first one, and the native form tolerates the rest staying empty.
	if !legacy {
		for idx, vals := range values {
			if len(vals) == 0 {
				m.addPending(item)
				return fmt.Errorf("还有问题未回答（第 %d 题未作答）", idx+1)
			}
		}
	}

	if len(item.Elicit) > 0 {
		content := make(map[string]any, len(items))
		for idx, vals := range values {
			if len(vals) == 0 {
				continue // legacy partial answer (see above)
			}
			qi := items[idx]
			ei := item.Elicit[idx]
			var consts, custom []string
			for _, v := range vals {
				if oi := matchQuestionOptionIndex(qi.Options, v); oi >= 0 && oi < len(ei.Consts) {
					consts = append(consts, ei.Consts[oi].Const)
				} else if qi.AllowCustom {
					custom = append(custom, v)
				} else {
					m.addPending(item)
					return errors.New("答案不在可选项里")
				}
			}
			switch {
			case ei.Multi:
				if len(consts) > 0 {
					content[ei.Key] = consts
				}
			case len(consts) > 0:
				content[ei.Key] = consts[0]
			case len(custom) > 0 && ei.OtherKey == "":
				content[ei.Key] = custom[0]
			}
			if len(custom) > 0 && ei.OtherKey != "" {
				content[ei.OtherKey] = strings.Join(custom, "; ")
			}
		}
		m.emit(protocol.ServerFrame{Type: protocol.ServerQuestionResolved, Source: src, CID: cid,
			Question: &protocol.Question{ID: requestID}})
		item.Reply <- pendingReply{Content: content}
		return nil
	}

	// Native session/request_permission question: one selected optionId.
	nativeID := ""
	sawCustom := false
	for idx, vals := range values {
		qi := items[idx]
		for _, v := range vals {
			if oi := matchQuestionOptionIndex(qi.Options, v); oi >= 0 {
				phoneID := qi.Options[oi].OptionID
				if mapped, ok := item.OptionNative[phoneID]; ok {
					nativeID = mapped
				} else {
					nativeID = phoneID
				}
				break
			}
			if qi.AllowCustom {
				sawCustom = true
			}
		}
		if nativeID != "" {
			break
		}
	}
	if nativeID == "" {
		m.addPending(item)
		if sawCustom {
			return errors.New("该提问通道不支持自定义回答，请选择一个选项")
		}
		return errors.New("答案不在可选项里")
	}
	m.emit(protocol.ServerFrame{Type: protocol.ServerQuestionResolved, Source: src, CID: cid,
		Question: &protocol.Question{ID: requestID}})
	item.Reply <- pendingReply{OptionID: nativeID}
	return nil
}

// Pending returns the outstanding cards of one session (re-pushed on reconnect).
func (m *Manager) Pending(src protocol.Source, cid string) ([]protocol.PermissionRequest, []protocol.Question) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var perms []protocol.PermissionRequest
	var qs []protocol.Question
	for _, item := range m.pending {
		if item.Source != src || item.CID != cid || item.Orphan {
			// Orphans were restored from disk after a restart (or their
			// agent died): no live request stands behind them, so they are
			// never re-pushed as if they were still answerable.
			continue
		}
		if item.Kind == "question" {
			qs = append(qs, item.Q)
		} else {
			perms = append(perms, item.Perm)
		}
	}
	return perms, qs
}

func (m *Manager) hasPending(src protocol.Source, cid string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, item := range m.pending {
		// Orphans can never be answered and are never shown; they must
		// not pin the session row to "pending" forever.
		if item.Source == src && item.CID == cid && !item.Orphan {
			return true
		}
	}
	return false
}

func (m *Manager) pendingFor(src protocol.Source, cid string) []*pendingItem {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []*pendingItem
	for _, item := range m.pending {
		if item.Source == src && item.CID == cid {
			out = append(out, item)
		}
	}
	return out
}

func (m *Manager) addPending(item *pendingItem) {
	m.mu.Lock()
	m.pending[item.ID] = item
	m.mu.Unlock()
	m.persistPending()
}

func (m *Manager) takePending(src protocol.Source, cid, requestID string) (*pendingItem, error) {
	m.mu.Lock()
	item := m.pending[requestID]
	if item == nil || item.Source != src || item.CID != cid {
		m.mu.Unlock()
		return nil, ErrPendingExpired
	}
	if item.Orphan {
		delete(m.pending, requestID)
		m.mu.Unlock()
		m.persistPending()
		return nil, ErrPendingExpired
	}
	delete(m.pending, requestID)
	m.mu.Unlock()
	m.persistPending()
	return item, nil
}

// expirePending drops a card whose agent process died underneath it: the
// card can never be answered, so it leaves the pending set (and the
// persisted file) and the phone is told it resolved by expiry.
// emitResolved tells every phone the card is terminally over. It is not
// an approval: the frame carries only the id, never an optionId.
func (m *Manager) emitResolved(item *pendingItem) {
	if item.Kind == "question" {
		m.emit(protocol.ServerFrame{Type: protocol.ServerQuestionResolved, Source: item.Source, CID: item.CID,
			Question: &protocol.Question{ID: item.ID}})
	} else {
		m.emit(protocol.ServerFrame{Type: protocol.ServerPermissionResolved, Source: item.Source, CID: item.CID,
			Permission: &protocol.PermissionRequest{ID: item.ID}})
	}
}

func (m *Manager) expirePending(item *pendingItem) {
	m.mu.Lock()
	cur := m.pending[item.ID]
	if cur != item {
		// Already resolved (or replaced): terminal state was reported
		// exactly once by whoever took it.
		m.mu.Unlock()
		return
	}
	delete(m.pending, item.ID)
	m.mu.Unlock()
	m.persistPending()
	m.emitResolved(item)
}

// finishPending is the single terminal exit for cancel/timeout: it
// removes the card, unblocks the agent with the empty (cancelled)
// outcome, persists, and emits the resolved frame so phones drop the
// card. Removing from the map first makes the emit exactly-once against
// Resolve*/expirePending racing the same id.
func (m *Manager) finishPending(id, optionID string) {
	m.mu.Lock()
	item := m.pending[id]
	if item != nil {
		delete(m.pending, id)
	}
	m.mu.Unlock()
	if item == nil {
		return
	}
	select {
	case item.Reply <- pendingReply{OptionID: optionID, Cancel: optionID == ""}:
	default:
	}
	m.persistPending()
	m.emitResolved(item)
}

func (m *Manager) markUnavailable(src protocol.Source, err error) {
	if err == nil || !errors.Is(err, ErrAuthRequired) {
		return
	}
	ss := m.sourceState(src)
	ss.bootMu.Lock()
	ss.available = false
	ss.reason = ErrAuthRequired.Error()
	ss.checkedAt = time.Now()
	ss.bootMu.Unlock()
}

// ---------------------------------------------------------------------------
// pending persistence
// ---------------------------------------------------------------------------

type pendingRecord struct {
	ID        string                     `json:"id"`
	Kind      string                     `json:"kind"`
	Source    protocol.Source            `json:"source"`
	CID       string                     `json:"cid"`
	Perm      protocol.PermissionRequest `json:"perm,omitempty"`
	Q         protocol.Question          `json:"question,omitempty"`
	CreatedAt int64                      `json:"createdAtMs"`
}

func (m *Manager) pendingPath() string {
	if m.opts.StateDir == "" {
		return ""
	}
	return filepath.Join(m.opts.StateDir, "pending.json")
}

func (m *Manager) persistPending() {
	path := m.pendingPath()
	if path == "" {
		return
	}
	m.mu.Lock()
	list := make([]pendingRecord, 0, len(m.pending))
	for _, it := range m.pending {
		if it.Orphan {
			// Orphans are unanswerable leftovers; do not rewrite them
			// to disk as if still live.
			continue
		}
		list = append(list, pendingRecord{
			ID: it.ID, Kind: it.Kind, Source: it.Source, CID: it.CID,
			Perm: it.Perm, Q: it.Q, CreatedAt: it.CreatedAt.UnixMilli(),
		})
	}
	m.mu.Unlock()
	b, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return
	}
	_ = os.MkdirAll(m.opts.StateDir, 0o700)
	tmp := path + ".tmp"
	if os.WriteFile(tmp, b, 0o600) == nil {
		_ = os.Rename(tmp, path)
	}
}

// loadPending restores cards so a phone that reconnects after a bridge restart
// still sees them. They are marked orphan: answering returns ErrPendingExpired.
func (m *Manager) loadPending() {
	path := m.pendingPath()
	if path == "" {
		return
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return
	}
	var list []pendingRecord
	if json.Unmarshal(b, &list) != nil {
		return
	}
	for _, r := range list {
		if r.ID == "" || r.CID == "" {
			continue
		}
		// Drop records persisted by an older bridge that still knew the
		// retired cli source: nothing can answer them any more, and keeping
		// them would show unanswerable cards on the phone.
		if !r.Source.Valid() {
			continue
		}
		item := &pendingItem{
			ID: r.ID, Kind: r.Kind, Source: r.Source, CID: r.CID,
			Perm: r.Perm, Q: r.Q, Reply: make(chan pendingReply, 1), Orphan: true,
			CreatedAt: time.UnixMilli(r.CreatedAt),
		}
		m.pending[r.ID] = item
	}
}

// ---------------------------------------------------------------------------
// idle reclaim
// ---------------------------------------------------------------------------

func (m *Manager) reclaim() {
	now := time.Now()
	m.mu.Lock()
	sources := make([]*sourceState, 0, len(m.sources))
	for _, ss := range m.sources {
		sources = append(sources, ss)
	}
	sess := make([]*sessionState, 0, len(m.sess))
	for _, s := range m.sess {
		sess = append(sess, s)
	}
	m.mu.Unlock()

	for _, s := range sess {
		if s.busy.Load() {
			continue
		}
		// Never block the reclaimer behind a running turn: if the session lock
		// is held, it is busy no matter what the flag said a moment ago.
		if !s.mu.TryLock() {
			continue
		}
		if now.Sub(s.lastUsed) > m.opts.IdleTimeout && s.queueLen() == 0 {
			s.setClient(nil)
		}
		s.mu.Unlock()
	}

	for _, ss := range sources {
		// Only reclaim a source when no session of it is mid-turn.
		busy := false
		ss.bootMu.Lock()
		last := ss.lastUsed
		ss.bootMu.Unlock()
		for _, s := range sess {
			if s.source != ss.source {
				continue
			}
			if s.busy.Load() {
				busy = true
			}
			if s.mu.TryLock() {
				if s.lastUsed.After(last) {
					last = s.lastUsed
				}
				s.mu.Unlock()
			}
		}
		if busy || now.Sub(last) < m.opts.IdleTimeout {
			continue
		}
		ss.bootMu.Lock()
		if ss.client != nil {
			m.opts.Logger.Printf("acp: reclaiming idle %s source", ss.source)
			ss.client.close()
			ss.client = nil
		}
		ss.bootMu.Unlock()
	}
}

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

func usableDir(dir string) (string, error) {
	dir = NormalizeHostCWD(dir)
	if dir == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", err
		}
		return home, nil
	}
	st, err := os.Stat(dir)
	if err != nil {
		return "", fmt.Errorf("工作目录不存在: %w", err)
	}
	if !st.IsDir() {
		return "", fmt.Errorf("工作目录不是文件夹: %s", dir)
	}
	return dir, nil
}

func newID(prefix string) string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("%s-%d", prefix, time.Now().UnixNano())
	}
	return prefix + "_" + hex.EncodeToString(b)
}

func isUUID(s string) bool {
	if len(s) != 36 {
		return false
	}
	for i, r := range s {
		if i == 8 || i == 13 || i == 18 || i == 23 {
			if r != '-' {
				return false
			}
			continue
		}
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F')) {
			return false
		}
	}
	return true
}

func parseRFC3339(s string) int64 {
	if s == "" {
		return 0
	}
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		if t, err := time.Parse(layout, s); err == nil {
			return t.UnixMilli()
		}
	}
	return 0
}
