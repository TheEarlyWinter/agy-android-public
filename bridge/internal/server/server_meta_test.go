package server

// v1.5.0, F5: PATCH /api/v1/sessions/{cid}/meta. The HTTP layer's three
// jobs are: authenticate (the route is behind s.authenticated), reject a
// non-UUID cid before it can reach any store, and hand the three-state patch
// to the engine untouched. What the store then does with it is covered by
// internal/acp/session_meta_test.go.

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/auth"
	"agy-android/shared/protocol"
)

// metaStub is a real Engine (via stubEngine) plus the optional meta half.
type metaStub struct {
	*stubEngine
	cid    string
	patch  acp.SessionMetaPatch
	called int
	meta   acp.SessionMeta
}

func (m *metaStub) PatchSessionMeta(src protocol.Source, cid string, patch acp.SessionMetaPatch) (acp.SessionMeta, error) {
	m.cid = cid
	m.patch = patch
	m.called++
	return m.meta, nil
}

type sessionMetaServer struct {
	*testServer
	meta *metaStub
}

// newSessionMetaServer builds the same signed fixture as newTestServer, but with an
// engine that can answer the meta route.
func newSessionMetaServer(t *testing.T) *sessionMetaServer {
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

	eng := &metaStub{stubEngine: &stubEngine{}}
	srv := New(Config{
		StateDir: state,
		Auth:     store,
		Engine:   eng,
		Logger:   log.New(io_discard{}, "", 0),
	})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	base := &testServer{
		t: t, srv: srv, ts: ts, engine: eng.stubEngine, store: store,
		devID: pair.DeviceID, key: protocol.DeviceKey(secret), gen: t.TempDir(), state: state,
	}
	return &sessionMetaServer{testServer: base, meta: eng}
}

func (s *sessionMetaServer) patchMeta(cid string, body string) *http.Response {
	s.t.Helper()
	return s.do("PATCH", "/api/v1/sessions/"+cid+"/meta", []byte(body), nil)
}

// TestPatchSessionMetaAppliesThreeState: the documented verb reaches the
// engine with the three-state body intact (nil = untouched, explicit false =
// clear) and echoes the resulting metadata as JSON.
func TestPatchSessionMetaAppliesThreeState(t *testing.T) {
	s := newSessionMetaServer(t)
	s.meta.meta = acp.SessionMeta{Pinned: true, PinnedAtMs: 1234, CustomTitle: "别名", Archived: true}

	resp := s.patchMeta(srvCID, `{"pinned":true,"customTitle":"别名","archived":true}`)
	var got acp.SessionMeta
	decodeBody(t, resp, &got)
	if !got.Pinned || !got.Archived || got.CustomTitle != "别名" || got.PinnedAtMs != 1234 {
		t.Fatalf("meta response wrong: %+v", got)
	}
	if s.meta.called != 1 || s.meta.cid != srvCID {
		t.Fatalf("engine not called once for %s: %+v", srvCID, s.meta)
	}
	if s.meta.patch.Pinned == nil || !*s.meta.patch.Pinned {
		t.Fatalf("pinned not forwarded: %+v", s.meta.patch)
	}
	if s.meta.patch.CustomTitle == nil || *s.meta.patch.CustomTitle != "别名" {
		t.Fatalf("title not forwarded: %+v", s.meta.patch)
	}

	// Absent fields must arrive as nil, i.e. "leave it alone".
	resp = s.patchMeta(srvCID, `{"archived":false}`)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status %d", resp.StatusCode)
	}
	resp.Body.Close()
	if s.meta.patch.Pinned != nil || s.meta.patch.CustomTitle != nil {
		t.Fatalf("absent fields should be nil: %+v", s.meta.patch)
	}
	if s.meta.patch.Archived == nil || *s.meta.patch.Archived {
		t.Fatalf("explicit false should be forwarded: %+v", s.meta.patch)
	}

	// An empty title is the "restore the host title" instruction, not absent.
	resp = s.patchMeta(srvCID, `{"customTitle":""}`)
	resp.Body.Close()
	if s.meta.patch.CustomTitle == nil || *s.meta.patch.CustomTitle != "" {
		t.Fatalf("empty title should be forwarded as set: %+v", s.meta.patch)
	}
}

// TestPatchSessionMetaRejectsBadCID: a non-UUID never reaches the store.
func TestPatchSessionMetaRejectsBadCID(t *testing.T) {
	s := newSessionMetaServer(t)
	for _, cid := range []string{"not-a-cid", "1234", "..%2Fescape"} {
		resp := s.patchMeta(cid, `{"pinned":true}`)
		var eb protocol.ErrorBody
		decodeBodyAllowStatus(t, resp, http.StatusBadRequest, &eb)
		if eb.Code != "bad_cid" {
			t.Fatalf("cid %q: expected bad_cid, got %+v", cid, eb)
		}
	}
	if s.meta.called != 0 {
		t.Fatalf("engine must not be called for a bad cid, called %d times", s.meta.called)
	}
}

// TestPatchSessionMetaRequiresSignature: the route is behind s.authenticated.
func TestPatchSessionMetaRequiresSignature(t *testing.T) {
	s := newSessionMetaServer(t)
	req, err := http.NewRequest("PATCH", s.ts.URL+"/api/v1/sessions/"+srvCID+"/meta",
		bytes.NewReader([]byte(`{"pinned":true}`)))
	if err != nil {
		t.Fatal(err)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unsigned PATCH should be 401, got %d", resp.StatusCode)
	}
	if s.meta.called != 0 {
		t.Fatal("unsigned request reached the engine")
	}
}

// TestPatchSessionMetaBadJSON: a malformed body is a 400, not a crash.
func TestPatchSessionMetaBadJSON(t *testing.T) {
	s := newSessionMetaServer(t)
	resp := s.patchMeta(srvCID, `{"pinned":`)
	var eb protocol.ErrorBody
	decodeBodyAllowStatus(t, resp, http.StatusBadRequest, &eb)
	if eb.Code != "bad_json" {
		t.Fatalf("expected bad_json, got %+v", eb)
	}
}

// TestPatchSessionMetaPostCompatibility: POST is accepted as the same write,
// so a client that only knows POST still works.
func TestPatchSessionMetaPostCompatibility(t *testing.T) {
	s := newSessionMetaServer(t)
	body := []byte(`{"pinned":false}`)
	resp := s.do("POST", "/api/v1/sessions/"+srvCID+"/meta", body, nil)
	var got acp.SessionMeta
	decodeBody(t, resp, &got)
	if s.meta.called != 1 || s.meta.patch.Pinned == nil || *s.meta.patch.Pinned {
		t.Fatalf("POST did not reach the engine as an unpin: %+v", s.meta.patch)
	}
}

// TestPatchSessionMetaUnsupportedEngine: an engine without the meta half (the
// read-only test engines) answers 501 instead of panicking, so the hard
// Engine interface stays untouched.
func TestPatchSessionMetaUnsupportedEngine(t *testing.T) {
	s := newTestServer(t) // plain stubEngine: no PatchSessionMeta
	resp := s.do("PATCH", "/api/v1/sessions/"+srvCID+"/meta", []byte(`{"pinned":true}`), nil)
	var eb protocol.ErrorBody
	decodeBodyAllowStatus(t, resp, http.StatusNotImplemented, &eb)
	if eb.Code != "meta_unsupported" {
		t.Fatalf("expected meta_unsupported, got %+v", eb)
	}
}

// decodeBodyAllowStatus is decodeBody with an explicit expected status, for
// the error paths (decodeBody insists on 200).
func decodeBodyAllowStatus(t *testing.T, resp *http.Response, status int, v any) {
	t.Helper()
	defer resp.Body.Close()
	if resp.StatusCode != status {
		t.Fatalf("expected %d, got %d", status, resp.StatusCode)
	}
	if err := json.NewDecoder(resp.Body).Decode(v); err != nil {
		t.Fatalf("decode: %v", err)
	}
}

var _ = time.Now
