package server

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/artifacts"
	"agy-android/bridge/internal/auth"
	"agy-android/shared/protocol"
)

const srvCID = "12345678-1111-2222-3333-444444444444"

// nonceSeq makes every signed test request use a fresh nonce even when the
// Windows clock resolution hands out identical nanosecond stamps.
var nonceSeq int64

// stubEngine is a real implementation of the Engine interface, backed by
// in-memory state, so the HTTP layer is tested without a subprocess.
type stubEngine struct {
	mu       sync.Mutex
	perm     []protocol.PermissionRequest
	question []protocol.Question
	prompts  []string
	steers   []string
	cancels  int
	resolved []string
	nextTurn uint64
	// promptGate, when set, blocks PromptTurn until closed (A08 tests).
	promptGate chan struct{}

	// Phase-8 external-sync knobs (set by the sync tests under mu).
	externalChanged   bool
	externalActive    bool
	refreshAdded      []protocol.Message
	refreshTotal      int64
	refreshLast       int64
	refreshChanged    bool
	refreshStale      bool
	refreshCalls      int
	stubLastAssistant int64
	stubLastBridge    int64
	timelineVersion   int
	steps             []protocol.TodoStep

	// Phase-10 (2A) knobs: the desktop-busy verdict (busyCalls left, then
	// idle) and the ordered call log the queue tests assert on.
	busyLeft   int
	busySeen   int
	busyReason string
	calls      []string
	activity   protocol.ActivityResponse
}

func (s *stubEngine) Availability(ctx context.Context) []protocol.SourceInfo {
	// Desktop is the only source left, so the report holds exactly one entry.
	return []protocol.SourceInfo{
		{Source: protocol.SourceDesktop, Available: true},
	}
}

func (s *stubEngine) Catalog(ctx context.Context) ([]protocol.ModelOption, []protocol.ConfigOption, []protocol.ConfigOption) {
	return []protocol.ModelOption{{ID: "gemini-4-neon", Name: "Gemini 4 Neon"}}, nil, nil
}

func (s *stubEngine) List(ctx context.Context, src protocol.Source) ([]protocol.SessionSummary, error) {
	return []protocol.SessionSummary{{CID: srvCID, Source: src, Title: "测试会话", UpdatedMs: 1, Pending: true}}, nil
}

func (s *stubEngine) New(ctx context.Context, src protocol.Source, cwd, model string) (protocol.CreateSessionResponse, error) {
	if cwd == "" {
		return protocol.CreateSessionResponse{}, fmt.Errorf("cwd required in stub")
	}
	return protocol.CreateSessionResponse{Source: src, CID: srvCID, CWD: cwd,
		Config: protocol.SessionConfig{Model: "gemini-4-neon", Models: []protocol.ModelOption{{ID: "gemini-4-neon"}}}}, nil
}

func (s *stubEngine) History(ctx context.Context, src protocol.Source, cid string) (protocol.HistoryResponse, error) {
	return s.HistoryQuery(ctx, src, cid, acp.HistoryQuery{})
}

func (s *stubEngine) HistoryQuery(ctx context.Context, src protocol.Source, cid string, q acp.HistoryQuery) (protocol.HistoryResponse, error) {
	if cid != srvCID {
		return protocol.HistoryResponse{}, fmt.Errorf("unknown session")
	}
	if q.SinceSeq == 0 && q.BeforeSeq == 0 && q.Limit == 0 {
		// Legacy unpaged fetch (the pre-paging tests expect the one message).
		return protocol.HistoryResponse{Source: src, CID: cid, Title: "历史", TotalSeq: 600,
			Messages: []protocol.Message{{ID: "m1", Role: protocol.RoleUser, Text: "你好", Seq: 1}}}, nil
	}
	msgs := make([]protocol.Message, 0, 600)
	for i := 1; i <= 600; i++ {
		msgs = append(msgs, protocol.Message{ID: fmt.Sprintf("m%d", i), Role: protocol.RoleUser, Text: "你好", Seq: int64(i)})
	}
	filtered := msgs
	if q.SinceSeq > 0 {
		filtered = filtered[:0]
		for _, m := range msgs {
			if m.Seq > q.SinceSeq {
				filtered = append(filtered, m)
			}
		}
	}
	if q.Limit > 0 && len(filtered) > q.Limit {
		filtered = filtered[len(filtered)-q.Limit:]
	}
	return protocol.HistoryResponse{Source: src, CID: cid, Title: "历史", TotalSeq: 600,
		Messages: filtered}, nil
}

func (s *stubEngine) Config(ctx context.Context, src protocol.Source, cid string, req protocol.SessionConfigRequest) (protocol.SessionConfig, error) {
	if req.Model != nil && !strings.HasPrefix(*req.Model, "gemini-") {
		return protocol.SessionConfig{}, fmt.Errorf("只支持 Gemini 系列模型")
	}
	return protocol.SessionConfig{Model: "gemini-4-neon"}, nil
}

func (s *stubEngine) Prompt(ctx context.Context, src protocol.Source, cid, text string, images []acp.Image) (string, error) {
	s.mu.Lock()
	s.prompts = append(s.prompts, fmt.Sprintf("%s|%d", text, len(images)))
	s.calls = append(s.calls, "prompt:"+text)
	s.mu.Unlock()
	return "end_turn", nil
}

func (s *stubEngine) RegisterPreparing(src protocol.Source, cid string) uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.nextTurn++
	return s.nextTurn
}

func (s *stubEngine) PromptTurn(ctx context.Context, src protocol.Source, cid, text string, images []acp.Image, turnID uint64, clientMessageID string) (string, error) {
	if s.promptGate != nil {
		<-s.promptGate
	}
	return s.Prompt(ctx, src, cid, text, images)
}

func (s *stubEngine) AbandonPreparing(src protocol.Source, cid string, turnID uint64) {}

func (s *stubEngine) Steer(ctx context.Context, src protocol.Source, cid, text string) error {
	s.mu.Lock()
	s.steers = append(s.steers, text)
	s.mu.Unlock()
	return nil
}

func (s *stubEngine) SteerWithClientID(ctx context.Context, src protocol.Source, cid, text string, clientMessageID string) error {
	return s.Steer(ctx, src, cid, text)
}

func (s *stubEngine) Cancel(ctx context.Context, src protocol.Source, cid string) error {
	s.mu.Lock()
	s.cancels++
	s.mu.Unlock()
	return nil
}

func (s *stubEngine) ResolvePermission(src protocol.Source, cid, requestID, optionID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, p := range s.perm {
		if p.ID == requestID {
			s.perm = append(s.perm[:i], s.perm[i+1:]...)
			s.resolved = append(s.resolved, requestID+":"+optionID)
			return nil
		}
	}
	return fmt.Errorf("该审批已失效")
}

func (s *stubEngine) ResolveQuestion(src protocol.Source, cid, requestID string, answers []string, itemAnswers map[string][]string) error {
	return nil
}

func (s *stubEngine) ConfigSnapshot(src protocol.Source, cid string) (protocol.SessionConfig, bool) {
	return protocol.SessionConfig{}, false
}

func (s *stubEngine) Pending(src protocol.Source, cid string) ([]protocol.PermissionRequest, []protocol.Question) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]protocol.PermissionRequest(nil), s.perm...), nil
}

func (s *stubEngine) ExternalChanged(src protocol.Source, cid string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.externalChanged
}

func (s *stubEngine) RefreshIfExternalChanged(ctx context.Context, src protocol.Source, cid string) ([]protocol.Message, int64, int64, bool, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.refreshCalls++
	s.calls = append(s.calls, "refresh")
	if !s.refreshChanged {
		return nil, s.refreshTotal, s.refreshLast, false, s.refreshStale, nil
	}
	return append([]protocol.Message(nil), s.refreshAdded...), s.refreshTotal, s.refreshLast, true, s.refreshStale, nil
}

// AllPending/RunningSessions/DesktopBusy are the phase-10 reads. The stub hands
// back whatever activity the test installed and counts DesktopBusy calls so a
// queued prompt can be made to converge after a known number of polls.

func (s *stubEngine) AllPending() ([]protocol.PendingPermissionItem, []protocol.PendingQuestionItem) {
	s.mu.Lock()
	defer s.mu.Unlock()
	perms := s.activity.Permissions
	qs := s.activity.Questions
	if perms == nil {
		perms = []protocol.PendingPermissionItem{}
	}
	if qs == nil {
		qs = []protocol.PendingQuestionItem{}
	}
	return perms, qs
}

func (s *stubEngine) RunningSessions() []protocol.RunningSessionItem {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.activity.Running == nil {
		return []protocol.RunningSessionItem{}
	}
	return s.activity.Running
}

func (s *stubEngine) DesktopBusy(src protocol.Source, cid string) acp.BusyVerdict {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.busySeen++
	if s.busyLeft > 0 {
		s.busyLeft--
		reason := s.busyReason
		if reason == "" {
			reason = acp.BusyReasonRunningStep
		}
		return acp.BusyVerdict{Busy: true, Reason: reason}
	}
	return acp.BusyVerdict{}
}

func (s *stubEngine) ExternalActiveRecently(src protocol.Source, cid string, window time.Duration) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.externalActive && window > 0
}

func (s *stubEngine) LastAssistantAt(src protocol.Source, cid string) int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.stubLastAssistant
}

func (s *stubEngine) LastBridgeWriteAt(src protocol.Source, cid string) int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.stubLastBridge
}

// TimelineVersion is configurable so a test can assert that a history_sync
// frame carries the numbering version of the path that produced it.
func (s *stubEngine) TimelineVersion(src protocol.Source, cid string) int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.timelineVersion
}

// Steps is the desktop checklist the subscribe replay and every history_sync
// frame carry.
func (s *stubEngine) Steps(src protocol.Source, cid string) []protocol.TodoStep {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]protocol.TodoStep(nil), s.steps...)
}

type stubMonitor struct{}

func (stubMonitor) Status(ctx context.Context, src protocol.Source, cid string) protocol.MonitorStatus {
	return protocol.MonitorStatus{
		Source: src, CID: cid,
		Context: &protocol.ContextStats{Turns: 3, LastCtx: 1234, Limit: 512000, Recent: []protocol.TurnStat{}},
		Quota:   &protocol.Quota{Weekly: &protocol.QuotaWindow{RemainingPct: 34}},
		AtMs:    time.Now().UnixMilli(),
	}
}

// ---------------------------------------------------------------------------
// fixture
// ---------------------------------------------------------------------------

type testServer struct {
	t      *testing.T
	srv    *Server
	ts     *httptest.Server
	engine *stubEngine
	store  *auth.Store
	devID  string
	key    []byte
	gen    string
	state  string
}

func newTestServer(t *testing.T) *testServer {
	t.Helper()
	state := t.TempDir()
	store, err := auth.NewStore(state)
	if err != nil {
		t.Fatal(err)
	}
	w, err := store.OpenWindow()
	if err != nil {
		t.Fatal(err)
	}
	pair, err := store.Pair(protocol.PairRequest{Code: w.Code, DeviceName: "test-phone"})
	if err != nil {
		t.Fatal(err)
	}
	secret, err := base64.RawURLEncoding.DecodeString(pair.DeviceSecret)
	if err != nil {
		t.Fatal(err)
	}

	gen := t.TempDir()
	root := filepath.Join(gen, "antigravity", "brain", srvCID)
	if err := os.MkdirAll(root, 0o755); err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 600, 300))
	for y := 0; y < 300; y++ {
		for x := 0; x < 600; x++ {
			img.Set(x, y, color.RGBA{10, 20, 30, 255})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "shot.png"), buf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
	text := []byte(strings.Repeat("hello range ", 100))
	if err := os.WriteFile(filepath.Join(root, "notes.txt"), text, 0o644); err != nil {
		t.Fatal(err)
	}

	engine := &stubEngine{perm: []protocol.PermissionRequest{{ID: "p1", Source: protocol.SourceDesktop, SessionID: srvCID}}}
	srv := New(Config{
		StateDir:  state,
		Auth:      store,
		Engine:    engine,
		Monitor:   stubMonitor{},
		Artifacts: artifacts.New(gen),
		Logger:    log.New(io_discard{}, "", 0),
	})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return &testServer{
		t: t, srv: srv, ts: ts, engine: engine, store: store,
		devID: pair.DeviceID, key: protocol.DeviceKey(secret), gen: gen, state: state,
	}
}

type io_discard struct{}

func (io_discard) Write(p []byte) (int, error) { return len(p), nil }

// do issues a signed request the way the phone does.
func (s *testServer) do(method, path string, body []byte, headers http.Header) *http.Response {
	s.t.Helper()
	req, err := http.NewRequest(method, s.ts.URL+path, bytes.NewReader(body))
	if err != nil {
		s.t.Fatal(err)
	}
	for k, vs := range headers {
		for _, v := range vs {
			req.Header.Add(k, v)
		}
	}
	if req.Header.Get(protocol.HeaderDeviceID) == "" {
		s.sign(req, body)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		s.t.Fatal(err)
	}
	return resp
}

func (s *testServer) sign(req *http.Request, body []byte) {
	ts := time.Now().Unix()
	n := atomic.AddInt64(&nonceSeq, 1)
	nonce := fmt.Sprintf("n-%d-%d", ts, n)
	req.Header.Set(protocol.HeaderDeviceID, s.devID)
	req.Header.Set(protocol.HeaderTime, strconv.FormatInt(ts, 10))
	req.Header.Set(protocol.HeaderNonce, nonce)
	req.Header.Set(protocol.HeaderSign, protocol.SignRequest(s.key, req.Method, req.URL.RequestURI(), ts, nonce, body))
}

func decodeBody(t *testing.T, resp *http.Response, v any) {
	t.Helper()
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		var eb protocol.ErrorBody
		_ = json.NewDecoder(resp.Body).Decode(&eb)
		t.Fatalf("status %d: %s", resp.StatusCode, eb.Error)
	}
	if err := json.NewDecoder(resp.Body).Decode(v); err != nil {
		t.Fatalf("decode: %v", err)
	}
}

// ---------------------------------------------------------------------------
// tests
// ---------------------------------------------------------------------------

func TestHealthIsOpenButEverythingElseIsSigned(t *testing.T) {
	s := newTestServer(t)

	resp, err := http.Get(s.ts.URL + "/api/v1/health")
	if err != nil {
		t.Fatal(err)
	}
	var health map[string]bool
	decodeBody(t, resp, &health)
	if !health["ok"] {
		t.Fatal("health is not ok")
	}

	// Without any signature.
	unauth, err := http.Get(s.ts.URL + "/api/v1/meta")
	if err != nil {
		t.Fatal(err)
	}
	defer unauth.Body.Close()
	if unauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unsigned meta = %d", unauth.StatusCode)
	}
	var eb protocol.ErrorBody
	_ = json.NewDecoder(unauth.Body).Decode(&eb)
	if eb.Code != "missing_signature" {
		t.Fatalf("code = %s", eb.Code)
	}

	// Properly signed.
	resp2 := s.do("GET", "/api/v1/meta", nil, nil)
	var meta protocol.Meta
	decodeBody(t, resp2, &meta)
	if meta.ProtocolMajor != ProtocolMajor || len(meta.Sources) != 1 {
		t.Fatalf("meta = %+v", meta)
	}
	if len(meta.ThoughtLevels) != 4 || len(meta.Modes) != 3 {
		t.Fatalf("defaults missing: %+v", meta)
	}
	if len(meta.Models) != 1 || meta.Models[0].ID != "gemini-4-neon" {
		t.Fatalf("catalog = %+v", meta.Models)
	}
	if meta.Sources[0].Source != protocol.SourceDesktop || !meta.Sources[0].Available {
		t.Fatalf("desktop source not reported: %+v", meta.Sources[0])
	}
}

// TestMetaApprovalPolicy checks the read-only approvalPolicy label added for
// the phone's settings page, and that leaving it unset keeps the field out.
func TestMetaApprovalPolicy(t *testing.T) {
	srv := New(Config{
		Engine:         &stubEngine{},
		Logger:         log.New(io_discard{}, "", 0),
		ApprovalPolicy: func() string { return "follow_desktop (auto)" },
	})
	rec := httptest.NewRecorder()
	srv.handleMeta(rec, httptest.NewRequest("GET", "/api/v1/meta", nil))
	var meta protocol.Meta
	if err := json.NewDecoder(rec.Body).Decode(&meta); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if meta.ApprovalPolicy != "follow_desktop (auto)" {
		t.Fatalf("approvalPolicy = %q", meta.ApprovalPolicy)
	}

	plain := New(Config{Engine: &stubEngine{}, Logger: log.New(io_discard{}, "", 0)})
	rec2 := httptest.NewRecorder()
	plain.handleMeta(rec2, httptest.NewRequest("GET", "/api/v1/meta", nil))
	if strings.Contains(rec2.Body.String(), "approvalPolicy") {
		t.Fatalf("unset policy leaked into meta: %s", rec2.Body.String())
	}
}

func TestTamperedAndReplayedRequestsAreRejected(t *testing.T) {
	s := newTestServer(t)
	body := []byte(`{"source":"desktop","cwd":"C:\\"}`)

	req, _ := http.NewRequest("POST", s.ts.URL+"/api/v1/sessions", bytes.NewReader(body))
	s.sign(req, body)
	// Tamper with the body after signing.
	req.Body = http.NoBody
	req.ContentLength = int64(len(body) + 2)
	req2, _ := http.NewRequest("POST", s.ts.URL+"/api/v1/sessions", bytes.NewReader(append(body, 'x')))
	for k, vs := range req.Header {
		for _, v := range vs {
			req2.Header.Add(k, v)
		}
	}
	resp, err := http.DefaultClient.Do(req2)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("tampered body = %d", resp.StatusCode)
	}

	// Replay the exact same signed request twice.
	req3, _ := http.NewRequest("GET", s.ts.URL+"/api/v1/sessions?source=desktop", nil)
	s.sign(req3, nil)
	first, err := http.DefaultClient.Do(req3)
	if err != nil {
		t.Fatal(err)
	}
	first.Body.Close()
	if first.StatusCode != http.StatusOK {
		t.Fatalf("first = %d", first.StatusCode)
	}
	replay, _ := http.NewRequest("GET", s.ts.URL+"/api/v1/sessions?source=desktop", nil)
	for k, vs := range req3.Header {
		for _, v := range vs {
			replay.Header.Add(k, v)
		}
	}
	second, err := http.DefaultClient.Do(replay)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Body.Close()
	if second.StatusCode != http.StatusUnauthorized {
		t.Fatalf("replay = %d", second.StatusCode)
	}
	var eb protocol.ErrorBody
	_ = json.NewDecoder(second.Body).Decode(&eb)
	if !strings.Contains(eb.Error, "nonce") {
		t.Fatalf("replay message = %q", eb.Error)
	}
}

func TestRevokedDeviceLosesAccess(t *testing.T) {
	s := newTestServer(t)
	if _, err := s.store.Revoke(s.devID); err != nil {
		t.Fatal(err)
	}
	resp := s.do("GET", "/api/v1/meta", nil, nil)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("revoked device = %d", resp.StatusCode)
	}
}

func TestPairWindowOverHTTP(t *testing.T) {
	s := newTestServer(t)
	// The fixture already consumed its window; a new one must exist.
	w, err := s.store.OpenWindow()
	if err != nil {
		t.Fatal(err)
	}
	body, _ := json.Marshal(protocol.PairRequest{Code: w.Code, DeviceName: "second"})
	resp, err := http.Post(s.ts.URL+"/api/v1/pair", "application/json", bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	var pr protocol.PairResponse
	decodeBody(t, resp, &pr)
	if pr.DeviceID == "" || pr.DeviceSecret == "" {
		t.Fatal("pair response incomplete")
	}
	// The window is gone now.
	body2, _ := json.Marshal(protocol.PairRequest{Code: w.Code})
	resp2, err := http.Post(s.ts.URL+"/api/v1/pair", "application/json", bytes.NewReader(body2))
	if err != nil {
		t.Fatal(err)
	}
	defer resp2.Body.Close()
	if resp2.StatusCode == http.StatusOK {
		t.Fatal("pairing code was reusable")
	}
}

func TestSessionsAndHistoryRoutes(t *testing.T) {
	s := newTestServer(t)

	resp := s.do("GET", "/api/v1/sessions?source=desktop", nil, nil)
	var list []protocol.SessionSummary
	decodeBody(t, resp, &list)
	if len(list) != 1 || !list[0].Pending {
		t.Fatalf("sessions = %+v", list)
	}

	resp = s.do("GET", "/api/v1/sessions/"+srvCID+"/history?source=desktop", nil, nil)
	var hist protocol.HistoryResponse
	decodeBody(t, resp, &hist)
	if len(hist.Messages) != 1 || hist.Messages[0].Text != "你好" {
		t.Fatalf("history = %+v", hist)
	}

	// Bad cid must be rejected before touching the agent.
	resp = s.do("GET", "/api/v1/sessions/not-a-uuid/history?source=desktop", nil, nil)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad cid = %d", resp.StatusCode)
	}

	// Config with a non-Gemini model is refused by the engine.
	cfgBody := []byte(`{"model":"claude-opus-5-5"}`)
	resp = s.do("POST", "/api/v1/sessions/"+srvCID+"/config", cfgBody, nil)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadGateway {
		t.Fatalf("non-gemini config = %d", resp.StatusCode)
	}
}

func TestUploadAndArtifactServing(t *testing.T) {
	s := newTestServer(t)

	// Upload a tiny PNG.
	img := image.NewRGBA(image.Rect(0, 0, 4, 4))
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	resp := s.do("POST", "/api/v1/sessions/"+srvCID+"/upload", buf.Bytes(), http.Header{"Content-Type": {"image/png"}})
	var up protocol.UploadResponse
	decodeBody(t, resp, &up)
	if up.Bytes != int64(buf.Len()) || up.MIME != "image/png" {
		t.Fatalf("upload = %+v", up)
	}
	if _, err := os.Stat(filepath.Join(s.state, "uploads", up.AttachmentID+".bin")); err != nil {
		t.Fatalf("attachment not stored: %v", err)
	}

	// A non-image body is refused.
	resp = s.do("POST", "/api/v1/sessions/"+srvCID+"/upload", []byte("not an image"), http.Header{"Content-Type": {"text/plain"}})
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnsupportedMediaType {
		t.Fatalf("text upload = %d", resp.StatusCode)
	}

	// Artifact listing.
	resp = s.do("GET", "/api/v1/artifacts?source=desktop&cid="+srvCID, nil, nil)
	var list protocol.ArtifactList
	decodeBody(t, resp, &list)
	if len(list.Artifacts) != 2 {
		t.Fatalf("artifacts = %+v", list.Artifacts)
	}

	// Thumbnail.
	resp = s.do("GET", "/api/v1/artifacts/"+srvCID+"/shot.png?source=desktop&thumb=300", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("thumb status = %d", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "image/jpeg" {
		t.Fatalf("thumb type = %s, want JPEG Q75", ct)
	}
	thumbData, _ := readAll(resp)
	thumbImg, err := jpeg.Decode(bytes.NewReader(thumbData))
	if err != nil || thumbImg.Bounds().Dx() != 300 {
		t.Fatalf("thumb not scaled: %v", err)
	}
	etag := resp.Header.Get("ETag")
	if etag == "" {
		t.Fatal("no ETag")
	}

	// Conditional request.
	h := http.Header{"If-None-Match": {etag}}
	resp = s.do("GET", "/api/v1/artifacts/"+srvCID+"/shot.png?source=desktop&thumb=300", nil, h)
	resp.Body.Close()
	if resp.StatusCode != http.StatusNotModified {
		t.Fatalf("etag = %d", resp.StatusCode)
	}

	// Range on the original text file.
	h = http.Header{"Range": {"bytes=0-4"}}
	resp = s.do("GET", "/api/v1/artifacts/"+srvCID+"/notes.txt?source=desktop", nil, h)
	data, _ := readAll(resp)
	if resp.StatusCode != http.StatusPartialContent {
		t.Fatalf("range status = %d", resp.StatusCode)
	}
	if string(data) != "hello" {
		t.Fatalf("range body = %q", data)
	}

	// Path traversal over HTTP.
	for _, evil := range []string{
		"/api/v1/artifacts/" + srvCID + "/../" + srvCID + "/notes.txt?source=desktop",
		"/api/v1/artifacts/" + srvCID + "/%2e%2e%2f%2e%2e%2fsecret.txt?source=desktop",
	} {
		req, _ := http.NewRequest("GET", s.ts.URL+evil, nil)
		s.sign(req, nil)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode == http.StatusOK {
			t.Fatalf("traversal served: %s", evil)
		}
	}
}

func readAll(resp *http.Response) ([]byte, error) {
	defer resp.Body.Close()
	var b bytes.Buffer
	_, err := b.ReadFrom(resp.Body)
	return b.Bytes(), err
}

func TestWebSocketSubscribeAndPrompt(t *testing.T) {
	s := newTestServer(t)

	wsURL, _ := url.Parse(s.ts.URL)
	wsURL.Scheme = "ws"
	wsURL.Path = "/api/v1/ws"

	h := http.Header{}
	req := &http.Request{Method: "GET", URL: wsURL}
	ts := time.Now().Unix()
	nonce := "ws-nonce-1"
	h.Set(protocol.HeaderDeviceID, s.devID)
	h.Set(protocol.HeaderTime, strconv.FormatInt(ts, 10))
	h.Set(protocol.HeaderNonce, nonce)
	h.Set(protocol.HeaderSign, protocol.SignRequest(s.key, "GET", wsURL.RequestURI(), ts, nonce, nil))

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, wsURL.String(), &websocket.DialOptions{HTTPHeader: h})
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.CloseNow()
	_ = req

	read := func() protocol.ServerFrame {
		readCtx, readCancel := context.WithTimeout(ctx, 10*time.Second)
		defer readCancel()
		_, data, err := conn.Read(readCtx)
		if err != nil {
			t.Fatalf("ws read: %v", err)
		}
		var f protocol.ServerFrame
		if err := json.Unmarshal(data, &f); err != nil {
			t.Fatalf("ws frame: %v", err)
		}
		return f
	}
	write := func(f protocol.ClientFrame) {
		b, _ := json.Marshal(f)
		wctx, wcancel := context.WithTimeout(ctx, 5*time.Second)
		defer wcancel()
		if err := conn.Write(wctx, websocket.MessageText, b); err != nil {
			t.Fatalf("ws write: %v", err)
		}
	}

	if f := read(); f.Type != protocol.ServerHello {
		t.Fatalf("first frame = %s", f.Type)
	}

	// Subscribing must re-push the pending approval and produce a monitor tick.
	write(protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})

	var sawPerm, sawTick bool
	for i := 0; i < 4 && (!sawPerm || !sawTick); i++ {
		f := read()
		switch f.Type {
		case protocol.ServerPermissionRequest:
			sawPerm = f.Permission != nil && f.Permission.ID == "p1"
		case protocol.ServerMonitorTick:
			sawTick = f.Monitor != nil && f.Monitor.Context != nil && f.Monitor.Context.Turns == 3
		}
	}
	if !sawPerm || !sawTick {
		t.Fatalf("subscribe did not replay state (perm=%v tick=%v)", sawPerm, sawTick)
	}

	// A prompt frame reaches the engine.
	write(protocol.ClientFrame{Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: "你好"})
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		s.engine.mu.Lock()
		n := len(s.engine.prompts)
		s.engine.mu.Unlock()
		if n == 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	s.engine.mu.Lock()
	prompts := append([]string(nil), s.engine.prompts...)
	s.engine.mu.Unlock()
	if len(prompts) != 1 || prompts[0] != "你好|0" {
		t.Fatalf("prompts = %+v", prompts)
	}

	// An unsigned socket is refused.
	_, resp, err := websocket.Dial(ctx, wsURL.String(), nil)
	if err == nil {
		t.Fatal("unsigned websocket accepted")
	}
	if resp == nil || resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unsigned ws status = %v", resp)
	}
}

func TestUnknownSourceRejected(t *testing.T) {
	s := newTestServer(t)
	resp := s.do("GET", "/api/v1/sessions?source=ftp", nil, nil)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad source = %d", resp.StatusCode)
	}
}

func TestMonitorRoute(t *testing.T) {
	s := newTestServer(t)
	resp := s.do("GET", "/api/v1/monitor/status?source=desktop&cid="+srvCID, nil, nil)
	var st protocol.MonitorStatus
	decodeBody(t, resp, &st)
	if st.Context == nil || st.Context.Turns != 3 || st.Quota == nil {
		t.Fatalf("monitor = %+v", st)
	}
	resp = s.do("GET", "/api/v1/monitor/status?source=desktop&cid=bad", nil, nil)
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad cid = %d", resp.StatusCode)
	}
}

// /meta reports the host name: explicit config wins, then AGY_HOST_NAME,
// then os.Hostname().
func TestMetaHostnameResolution(t *testing.T) {
	s := newTestServer(t)
	resp := s.do("GET", "/api/v1/meta", nil, nil)
	var meta protocol.Meta
	decodeBody(t, resp, &meta)
	if want, _ := os.Hostname(); meta.Hostname != want {
		t.Fatalf("meta hostname %q, want os hostname %q", meta.Hostname, want)
	}

	t.Setenv("AGY_HOST_NAME", "书房工作站")
	s2 := New(Config{Logger: log.New(ioDiscard{}, "", 0)})
	if s2.cfg.HostName != "书房工作站" {
		t.Fatalf("env hostname = %q", s2.cfg.HostName)
	}
	s3 := New(Config{Logger: log.New(ioDiscard{}, "", 0), HostName: "显式名"})
	if s3.cfg.HostName != "显式名" {
		t.Fatalf("explicit hostname = %q", s3.cfg.HostName)
	}
}

type ioDiscard struct{}

func (ioDiscard) Write(p []byte) (int, error) { return len(p), nil }
