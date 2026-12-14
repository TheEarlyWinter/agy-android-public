// Package server exposes the phone-facing HTTP + WebSocket API.
//
// Default binding is 127.0.0.1:18766 and nothing else. Every route except
// GET /api/v1/health and the 60-second pairing window requires a valid
// X-Device-Id / X-Timestamp / X-Nonce / X-Signature quartet.
//
// 18766 is the default bridge port. Pass `serve -addr` to override it if
// another local service is already bound there.
package server

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/artifacts"
	"agy-android/bridge/internal/auth"
	"agy-android/shared/protocol"
)

// Engine is the ACP facade.
type Engine interface {
	Availability(ctx context.Context) []protocol.SourceInfo
	Catalog(ctx context.Context) ([]protocol.ModelOption, []protocol.ConfigOption, []protocol.ConfigOption)
	List(ctx context.Context, src protocol.Source) ([]protocol.SessionSummary, error)
	New(ctx context.Context, src protocol.Source, cwd, model string) (protocol.CreateSessionResponse, error)
	History(ctx context.Context, src protocol.Source, cid string) (protocol.HistoryResponse, error)
	HistoryQuery(ctx context.Context, src protocol.Source, cid string, q acp.HistoryQuery) (protocol.HistoryResponse, error)
	Config(ctx context.Context, src protocol.Source, cid string, req protocol.SessionConfigRequest) (protocol.SessionConfig, error)
	Prompt(ctx context.Context, src protocol.Source, cid, text string, images []acp.Image) (string, error)
	// RegisterPreparing/PromptTurn/AbandonPreparing are the audit-A08
	// send lifecycle: dispatch registers synchronously, preparation runs
	// async, PromptTurn re-checks cancellation before issuing.
	RegisterPreparing(src protocol.Source, cid string) uint64
	PromptTurn(ctx context.Context, src protocol.Source, cid, text string, images []acp.Image, turnID uint64, clientMessageID string) (string, error)
	AbandonPreparing(src protocol.Source, cid string, turnID uint64)
	Steer(ctx context.Context, src protocol.Source, cid, text string) error
	SteerWithClientID(ctx context.Context, src protocol.Source, cid, text string, clientMessageID string) error
	Cancel(ctx context.Context, src protocol.Source, cid string) error
	ResolvePermission(src protocol.Source, cid, requestID, optionID string) error
	ResolveQuestion(src protocol.Source, cid, requestID string, answers []string, itemAnswers map[string][]string) error
	// ConfigSnapshot reports a session's known config axes for the
	// subscribe-time session_config replay (v1.4.1); ok=false when the
	// bridge knows nothing about the session yet.
	ConfigSnapshot(src protocol.Source, cid string) (protocol.SessionConfig, bool)
	Pending(src protocol.Source, cid string) ([]protocol.PermissionRequest, []protocol.Question)
	// Phase-10 read-only aggregates (step 10.1): every answerable card of every
	// source, and every turn that is running right now. Both return empty
	// slices (never nil) when there is nothing to report.
	AllPending() ([]protocol.PendingPermissionItem, []protocol.PendingQuestionItem)
	RunningSessions() []protocol.RunningSessionItem
	// DesktopBusy judges from the transcript tail whether the desktop app is
	// still working on a session (step 10.5.2, plan 2A).
	DesktopBusy(src protocol.Source, cid string) acp.BusyVerdict
	// Phase-8 external sync (desktop app -> phone): cheap disk-change check,
	// the close+reload refresh, the 3s anti-collision window, and the two
	// stamps the list scanner needs to stay quiet about the phone's own turns.
	ExternalChanged(src protocol.Source, cid string) bool
	// staleBaseline is true when the returned messages are a whole timeline
	// the phone must replace rather than merge (the file was truncated or
	// rewritten, or the reader was rebuilt); the frame carries it as
	// stale_baseline next to total_seq.
	RefreshIfExternalChanged(ctx context.Context, src protocol.Source, cid string) (added []protocol.Message, totalSeq int64, lastAssistantAt int64, changed, staleBaseline bool, err error)
	ExternalActiveRecently(src protocol.Source, cid string, window time.Duration) bool
	LastAssistantAt(src protocol.Source, cid string) int64
	LastBridgeWriteAt(src protocol.Source, cid string) int64
	// TimelineVersion is the numbering that produced this session's Seq
	// (protocol.TimelineVersionTranscript when the transcript reader owns it,
	// 0 for the legacy ACP replay). Every history_sync frame carries it.
	TimelineVersion(src protocol.Source, cid string) int
	// Steps is the newest update_steps checklist known for a session, live or
	// read from its transcript. nil means "the agent never published one".
	Steps(src protocol.Source, cid string) []protocol.TodoStep
}

// sessionMetaEngine is the optional half of Engine that owns the phone's
// pin / alias / archive table (v1.5.0, F5). It is an assertion rather than a
// hard Engine method so the many read-only test engines keep compiling: an
// engine that does not implement it simply answers 501 on that one route.
type sessionMetaEngine interface {
	PatchSessionMeta(src protocol.Source, cid string, patch acp.SessionMetaPatch) (acp.SessionMeta, error)
}

// Monitor is the read-only transcript/quota reader.
type Monitor interface {
	Status(ctx context.Context, src protocol.Source, cid string) protocol.MonitorStatus
}

// Artifacts is the read-only gallery.
type Artifacts interface {
	List(src protocol.Source, cid string) (protocol.ArtifactList, error)
	Resolve(src protocol.Source, cid, rel string) (string, os.FileInfo, error)
	Thumb(src protocol.Source, cid, rel string, width int) ([]byte, string, error)
}

// Config wires a Server.
type Config struct {
	Addr      string
	StateDir  string
	Auth      *auth.Store
	Engine    Engine
	Monitor   Monitor
	Artifacts Artifacts
	Logger    *log.Logger
	AppName   string
	// HostName is what /meta reports as hostname. Empty resolves in New:
	// AGY_HOST_NAME, else os.Hostname().
	HostName string
	// GenDir is the Antigravity data root the sessions_dirty scanner stats
	// (transcripts only, read-only). Empty disables the scanner.
	GenDir  string
	MaxBody int64
	Uploads int64
	Version string
	// ApprovalPolicy, when set, labels the bridge's live approval policy in
	// /api/v1/meta (e.g. "follow_desktop (auto)"). Nil leaves the field out,
	// so embedded users and old tests are unaffected. The label reflects the
	// bridge's own gate: it auto-approves every non-high-risk permission
	// request (edits and MCP tools included), not the desktop's command-only
	// EAGER scope.
	ApprovalPolicy func() string
}

// Server owns the mux and the WebSocket hub.
type Server struct {
	cfg Config
	mux *http.ServeMux
	hub *Hub
	log *log.Logger

	// Sync cadences. Fields (not constants) so tests can shrink them; New
	// installs the production defaults from the spec.
	//
	// v1.3.1 tightened all four once the read side stopped costing a
	// session/load: a poll is now a stat (~15µs) plus at most the appended
	// bytes, so 250ms is affordable where 1.5s was not.
	syncPoll     time.Duration
	syncDebounce time.Duration
	syncMaxDelay time.Duration
	scanInterval time.Duration

	// Phase-10 (2A) queue cadences, same rule: 1.5s stat poll, a 2.5s settled
	// window before dispatching, 30 minutes before giving up on a queue.
	queuePoll    time.Duration
	queueSettle  time.Duration
	queueTimeout time.Duration
	// queueNowFn is the queue machinery's clock (nil = time.Now): each
	// parked item carries its own enqueue instant for its independent
	// timeout budget (audit A06), and tests freeze/advance it to force
	// exact expiry interleavings.
	queueNowFn func() time.Time

	// qmu guards the per-session pending-message queues and the set of live
	// watchers (queue.go). The watcher count is per key, so a second queued
	// message never starts a second poller.
	qmu    sync.Mutex
	queues map[string][]queuedPrompt
	qwatch map[string]bool
	// Review fix 2/3 queue bookkeeping, all under qmu:
	// qVersions is the per-session mutation counter stamped on every
	// queue frame; qInFlight holds dispatcher-claimed items (atomic
	// cancel-vs-dispatch boundary); qTomb remembers retired items'
	// outcomes so a repeated cancel gets a precise, idempotent answer
	// instead of an ambiguous not_found.
	qVersions  map[string]int64
	qInFlight  map[string]queuedPrompt
	qTomb      map[string]queueTombstone
	qTombOrder []string
	// queueEpoch is this process's queue incarnation id, minted in New
	// and stamped on every queue frame: after a restart the version
	// counters restart at 1, and only the epoch change tells the phone
	// "new incarnation" apart from a stale frame.
	queueEpoch string

	scanOnce      sync.Once
	scanMu        sync.Mutex
	scanBaseline  map[string]transcriptStamp
	scanPrimed    bool // explicit first-tick marker (audit A17): an empty first scan still primes
	scanLastDirty map[string]time.Time

	skillMu    sync.Mutex
	skillCache map[string]skillCacheEntry
}

// DefaultAddr is where the daemon listens unless -addr says otherwise. It is
// one constant so that `serve`, `pair` and the docs cannot drift apart.
const DefaultAddr = "127.0.0.1:18766"

// uploadEnvelopeSlack is the headroom the auth middleware adds to the
// upload body cap for /upload only. The Android client posts images as
// multipart/form-data (OkHttp MultipartBody.FORM, field "file"), so the body on
// the wire is the image plus boundary lines and part headers. Those bytes are
// envelope, not image: they must be read (so the signed body can be verified)
// without counting against the 15 MiB image limit. 64 KiB covers any sane
// single-part envelope with room to spare.
const uploadEnvelopeSlack int64 = 64 << 10

// New builds the server and registers every route.
func New(cfg Config) *Server {
	if cfg.Addr == "" {
		cfg.Addr = DefaultAddr
	}
	if cfg.Logger == nil {
		cfg.Logger = log.New(os.Stderr, "bridge ", log.LstdFlags)
	}
	if cfg.MaxBody == 0 {
		cfg.MaxBody = 2 << 20 // 2MB for JSON bodies
	}
	if cfg.Uploads == 0 {
		cfg.Uploads = 15 << 20 // 15MB per image, per the plan
	}
	if cfg.AppName == "" {
		cfg.AppName = "agy-bridge"
	}
	if cfg.HostName == "" {
		cfg.HostName = os.Getenv("AGY_HOST_NAME")
	}
	if cfg.HostName == "" {
		if h, err := os.Hostname(); err == nil {
			cfg.HostName = h
		}
	}
	s := &Server{cfg: cfg, mux: http.NewServeMux(), log: cfg.Logger, hub: newHub(),
		// v1.3.1 sub-second sync: 250ms poll, 200ms settle, 1s ceiling. The
		// phase-8 values (1500/1200/4000) existed because every tick that saw
		// a change paid a 3.6s session/load; the transcript read is ~1ms, so
		// they were only ever added latency.
		syncPoll:     250 * time.Millisecond,
		syncDebounce: 200 * time.Millisecond,
		syncMaxDelay: 1000 * time.Millisecond,
		scanInterval: 2 * time.Second,
		scanBaseline: map[string]transcriptStamp{},
		queuePoll:    1500 * time.Millisecond,
		queueSettle:  2500 * time.Millisecond,
		queueTimeout: 30 * time.Minute,
		queues:       map[string][]queuedPrompt{},
		qwatch:       map[string]bool{},
		qVersions:    map[string]int64{},
		qInFlight:    map[string]queuedPrompt{},
		qTomb:        map[string]queueTombstone{},
		queueEpoch:   newQueueEpoch(),
	}
	s.routes()
	return s
}

// Handler returns the root handler.
func (s *Server) Handler() http.Handler { return gzipMiddleware(s.mux) }

// Hub exposes the frame fan-out (the ACP manager emits into it).
func (s *Server) Hub() *Hub { return s.hub }

func (s *Server) routes() {
	s.mux.HandleFunc("GET /api/v1/health", s.handleHealth)
	s.mux.HandleFunc("POST /api/v1/pair", s.handlePair)

	s.mux.Handle("GET /api/v1/meta", s.authenticated(s.handleMeta))
	s.mux.Handle("GET /api/v1/activity", s.authenticated(s.handleActivity))
	s.mux.Handle("GET /api/v1/sessions", s.authenticated(s.handleSessions))
	s.mux.Handle("POST /api/v1/sessions", s.authenticated(s.handleCreateSession))
	// Pin / alias / archive (v1.5.0, F5). PATCH is the documented verb;
	// POST is accepted as the same operation so an old client that only
	// knows POST is not locked out.
	s.mux.Handle("PATCH /api/v1/sessions/{cid}/meta", s.authenticated(s.handleSessionMeta))
	s.mux.Handle("POST /api/v1/sessions/{cid}/meta", s.authenticated(s.handleSessionMeta))
	s.mux.Handle("GET /api/v1/skills", s.authenticated(s.handleGlobalSkills))
	s.mux.Handle("GET /api/v1/sessions/{cid}/skills", s.authenticated(s.handleSkills))
	s.mux.Handle("GET /api/v1/sessions/{cid}/history", s.authenticated(s.handleHistory))
	s.mux.Handle("POST /api/v1/sessions/{cid}/config", s.authenticated(s.handleConfig))
	s.mux.Handle("POST /api/v1/sessions/{cid}/permissions/{requestId}/resolve", s.authenticated(s.handleResolvePermission))
	s.mux.Handle("POST /api/v1/sessions/{cid}/upload", s.authenticated(s.handleUpload))
	s.mux.Handle("GET /api/v1/monitor/status", s.authenticated(s.handleMonitor))
	s.mux.Handle("GET /api/v1/artifacts", s.authenticated(s.handleArtifacts))
	s.mux.Handle("GET /api/v1/artifacts/{cid}/{relpath...}", s.authenticated(s.handleArtifactFile))
	s.mux.Handle("GET /api/v1/ws", s.authenticated(s.handleWS))
}

// ListenAndServe runs until ctx is cancelled.
func (s *Server) ListenAndServe(ctx context.Context) error {
	ln, err := net.Listen("tcp", s.cfg.Addr)
	if err != nil {
		return err
	}
	srv := &http.Server{
		Handler:           s.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
	}()
	s.log.Printf("listening on http://%s", s.cfg.Addr)
	err = srv.Serve(ln)
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}

// ---------------------------------------------------------------------------
// middleware
// ---------------------------------------------------------------------------

func (s *Server) authenticated(next http.HandlerFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		max := s.cfg.MaxBody
		if strings.HasSuffix(r.URL.Path, "/upload") {
			// Only the multipart envelope gets slack. A bare body keeps the
			// historic ceiling exactly, so an oversized raw upload is still
			// refused by this middleware with its original wording.
			max = s.cfg.Uploads
			if isMultipartUpload(r) {
				max = s.cfg.Uploads + uploadEnvelopeSlack
			}
		}
		body, err := io.ReadAll(io.LimitReader(r.Body, max+1))
		if err != nil {
			writeError(w, http.StatusBadRequest, "bad_body", "读取请求体失败")
			return
		}
		if int64(len(body)) > max {
			writeError(w, http.StatusRequestEntityTooLarge, "too_large", "请求体超过上限")
			return
		}
		_ = r.Body.Close()
		r.Body = io.NopCloser(bytes.NewReader(body))

		if _, err := s.cfg.Auth.Verify(r, body); err != nil {
			status := http.StatusUnauthorized
			code := "unauthorized"
			switch {
			case errors.Is(err, auth.ErrLocked):
				status, code = http.StatusTooManyRequests, "locked"
			case errors.Is(err, auth.ErrMissingHeaders):
				code = "missing_signature"
			}
			writeError(w, status, code, err.Error())
			return
		}
		next(w, r)
	})
}

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, msg string) {
	writeJSON(w, status, protocol.ErrorBody{Error: msg, Code: code})
}

// sourceOf validates the ?source= parameter, defaulting to desktop. Desktop is
// the only source left, so anything else is rejected.
func sourceOf(r *http.Request) (protocol.Source, bool) {
	q := strings.TrimSpace(r.URL.Query().Get("source"))
	if q == "" {
		return protocol.SourceDesktop, true
	}
	src := protocol.Source(q)
	if !src.Valid() {
		return "", false
	}
	return src, true
}

func (s *Server) uploadsDir() string { return filepath.Join(s.cfg.StateDir, "uploads") }

// loadImages reads attachment files for a prompt.
//
// Pre-1.5.0 attachments are pictures and load exactly as before. A document
// (meta kind == "file") additionally gets a read-only copy under
// <state>/uploads/files/<cid>/<att_id>_<safe_name> so the agent's read_file
// sees the real extension, and that absolute path rides along in Image.
func (s *Server) loadImages(ids []string) ([]acp.Image, error) {
	out := make([]acp.Image, 0, len(ids))
	for _, id := range ids {
		if !safeAttachmentID(id) {
			return nil, errors.New("非法的附件 id")
		}
		base := filepath.Join(s.uploadsDir(), id)
		meta, err := os.ReadFile(base + ".json")
		if err != nil {
			return nil, errors.New("附件不存在或已过期: " + id)
		}
		var m struct {
			MIME string `json:"mime"`
			Name string `json:"name"`
			Kind string `json:"kind"`
			Ext  string `json:"ext"`
			CID  string `json:"cid"`
		}
		if json.Unmarshal(meta, &m) != nil || m.MIME == "" {
			return nil, errors.New("附件元数据损坏: " + id)
		}
		data, err := os.ReadFile(base + ".bin")
		if err != nil {
			return nil, errors.New("附件读取失败: " + id)
		}
		image := acp.Image{MIME: m.MIME, Data: data}
		if m.Kind == acp.KindFile {
			name := acp.SanitizeFileName(m.Name)
			if name == "" {
				name = "attachment" + m.Ext
			}
			hostPath, err := s.materializeAttachmentFile(m.CID, id, name, data)
			if err != nil {
				return nil, errors.New("附件副本写入失败: " + id)
			}
			image.Kind = acp.KindFile
			image.Name = name
			image.FilePath = hostPath
		}
		out = append(out, image)
	}
	return out, nil
}

// materializeAttachmentFile writes (or reuses) the read-only copy a document
// attachment is replayed from. Writing is idempotent: re-sending the same
// attachment must not fail just because an earlier prompt already marked the
// copy read-only.
func (s *Server) materializeAttachmentFile(cid, id, name string, data []byte) (string, error) {
	if !artifacts.ValidCID(cid) {
		return "", errors.New("附件元数据缺少会话 id")
	}
	dir := filepath.Join(s.uploadsDir(), "files", cid)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	// The path handed to the model must be absolute: -state may be a
	// relative path, and a relative FilePath would point wherever the
	// agent's working directory happens to be.
	target, err := filepath.Abs(filepath.Join(dir, id+"_"+name))
	if err != nil {
		return "", err
	}
	if current, err := os.ReadFile(target); err == nil && bytes.Equal(current, data) {
		return target, nil
	}
	// A copy from an earlier prompt is read-only (0o400). On Windows a
	// read-only file cannot be removed or truncated (Access is denied), so
	// restore writability BEFORE deleting; the fresh copy goes back to
	// read-only below only after it is fully written.
	_ = os.Chmod(target, 0o600)
	_ = os.Remove(target)
	if err := os.WriteFile(target, data, 0o600); err != nil {
		return "", err
	}
	_ = os.Chmod(target, 0o400)
	return target, nil
}

func safeAttachmentID(id string) bool {
	if len(id) < 8 || len(id) > 64 {
		return false
	}
	for _, r := range id {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			continue
		}
		return false
	}
	return true
}
