package server

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// metaEngine reuses the shared stub for every other Engine method and only
// replaces the session list, which is where /meta's folder suggestions come
// from.
type metaEngine struct {
	*stubEngine
	sessions []protocol.SessionSummary
	listErr  error
}

func (e *metaEngine) List(ctx context.Context, src protocol.Source) ([]protocol.SessionSummary, error) {
	if e.listErr != nil {
		return nil, e.listErr
	}
	return e.sessions, nil
}

func metaServer(eng *metaEngine) *Server {
	return New(Config{Engine: eng, Logger: log.New(io_discard{}, "", 0)})
}

func getMeta(t *testing.T, srv *Server) protocol.Meta {
	t.Helper()
	rec := httptest.NewRecorder()
	srv.handleMeta(rec, httptest.NewRequest("GET", "/api/v1/meta", nil))
	if rec.Code != 200 {
		t.Fatalf("status %d: %s", rec.Code, rec.Body.String())
	}
	var meta protocol.Meta
	if err := json.NewDecoder(rec.Body).Decode(&meta); err != nil {
		t.Fatalf("decode: %v", err)
	}
	return meta
}

// The suggestion row is the session list, newest first, deduplicated, with
// the newest folder doubling as the host's default.
func TestMetaRecentCwdsNewestFirstDeduped(t *testing.T) {
	eng := &metaEngine{stubEngine: &stubEngine{}, sessions: []protocol.SessionSummary{
		{CID: "a", CWD: `C:\work\agy-android`, UpdatedMs: 300},
		{CID: "b", CWD: `C:\work\agy-android\`, UpdatedMs: 100}, // same folder, older, trailing sep
		{CID: "c", CWD: `C:\work\notes`, UpdatedMs: 200},
		{CID: "d", CWD: "", UpdatedMs: 250},                                   // no cwd at all
		{CID: "e", CWD: `c:\WORK\agy-android`, UpdatedMs: 50},                 // same folder, other case
		{CID: "f", CWD: filepath.Join(os.TempDir(), "probe"), UpdatedMs: 400}, // probe
	}}
	meta := getMeta(t, metaServer(eng))

	want := []string{`C:\work\agy-android`, `C:\work\notes`}
	if len(meta.RecentCWDs) != len(want) {
		t.Fatalf("recentCwds = %v, want %v", meta.RecentCWDs, want)
	}
	for i, dir := range want {
		if meta.RecentCWDs[i] != dir {
			t.Fatalf("recentCwds[%d] = %q, want %q (all: %v)", i, meta.RecentCWDs[i], dir, meta.RecentCWDs)
		}
	}
	if meta.DefaultCWD != want[0] {
		t.Fatalf("defaultCwd = %q, want %q", meta.DefaultCWD, want[0])
	}
}

func TestMetaRecentCwdsCapped(t *testing.T) {
	sessions := make([]protocol.SessionSummary, 0, 20)
	for i := 0; i < 20; i++ {
		sessions = append(sessions, protocol.SessionSummary{
			CID:       string(rune('a' + i)),
			CWD:       filepath.Join(`C:\work`, strings.Repeat("p", i+1)),
			UpdatedMs: int64(i),
		})
	}
	meta := getMeta(t, metaServer(&metaEngine{stubEngine: &stubEngine{}, sessions: sessions}))
	if len(meta.RecentCWDs) != recentCwdsMax {
		t.Fatalf("recentCwds length = %d, want %d", len(meta.RecentCWDs), recentCwdsMax)
	}
	// Newest first: the 20th folder is the cap's first entry.
	if want := strings.Repeat("p", 20); meta.RecentCWDs[0] != filepath.Join(`C:\work`, want) {
		t.Fatalf("recentCwds[0] = %q", meta.RecentCWDs[0])
	}
}

// A host with nothing to suggest still answers: the default falls back to
// the bridge's own working directory and the recent list stays absent from
// the wire (omitempty), so an old phone sees exactly the v1.4.1 payload.
func TestMetaNoSessionsFallsBackToWorkingDir(t *testing.T) {
	srv := metaServer(&metaEngine{stubEngine: &stubEngine{}})
	rec := httptest.NewRecorder()
	srv.handleMeta(rec, httptest.NewRequest("GET", "/api/v1/meta", nil))
	body := rec.Body.String()

	wd, _ := os.Getwd()
	if !strings.Contains(body, `"defaultCwd"`) {
		// Only true when the working directory is itself unusable (a temp
		// tree, a filesystem root); then the field is honestly absent.
		if usableCWD(wd) {
			t.Fatalf("defaultCwd missing from %s", body)
		}
		return
	}
	if strings.Contains(body, `"recentCwds"`) {
		t.Fatalf("empty recent list leaked into meta: %s", body)
	}
	var meta protocol.Meta
	if err := json.Unmarshal(rec.Body.Bytes(), &meta); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if meta.DefaultCWD != filepath.Clean(wd) {
		t.Fatalf("defaultCwd = %q, want %q", meta.DefaultCWD, wd)
	}
}

// A failing session list must never fail /meta — the sheet just gets no
// chips.
func TestMetaSurvivesSessionListError(t *testing.T) {
	meta := getMeta(t, metaServer(&metaEngine{
		stubEngine: &stubEngine{},
		listErr:    errors.New("agent not running"),
	}))
	if len(meta.RecentCWDs) != 0 {
		t.Fatalf("recentCwds = %v, want none", meta.RecentCWDs)
	}
	if meta.ProtocolMajor != ProtocolMajor {
		t.Fatalf("meta incomplete: %+v", meta)
	}
}

func TestMergeRecentCWDsDropsUnusablePaths(t *testing.T) {
	got := mergeRecentCWDs([]protocol.SessionSummary{
		{CWD: "   ", UpdatedMs: 9},
		{CWD: `C:\`, UpdatedMs: 8},
		{CWD: "/", UpdatedMs: 7},
		{CWD: `C:\work\go-build123\b001`, UpdatedMs: 6},
		{CWD: `C:\work\proj`, UpdatedMs: 5},
	}, recentCwdsMax)
	if len(got) != 1 || got[0] != `C:\work\proj` {
		t.Fatalf("merged = %v", got)
	}
	if mergeRecentCWDs(nil, recentCwdsMax) != nil {
		t.Fatal("no sessions must mean no list")
	}
}

// DefaultCWD rides on the real handler too: the newest session's folder is
// preferred over the process working directory.
func TestMetaDefaultCwdPrefersNewestSession(t *testing.T) {
	eng := &metaEngine{stubEngine: &stubEngine{}, sessions: []protocol.SessionSummary{
		{CWD: filepath.Join(`C:\work`, "old"), UpdatedMs: int64(time.Now().Add(-time.Hour).UnixMilli())},
		{CWD: filepath.Join(`C:\work`, "new"), UpdatedMs: time.Now().UnixMilli()},
	}}
	meta := getMeta(t, metaServer(eng))
	if want := filepath.Join(`C:\work`, "new"); meta.DefaultCWD != want {
		t.Fatalf("defaultCwd = %q, want %q", meta.DefaultCWD, want)
	}
	if len(meta.RecentCWDs) != 2 || meta.RecentCWDs[0] != meta.DefaultCWD {
		t.Fatalf("recentCwds = %v (default %q)", meta.RecentCWDs, meta.DefaultCWD)
	}
}

// Windows ACP session/list reports URI-style paths with a leading slash
// ("/C:/Users/alice"). NormalizeHostCWD must strip that leading slash
// before cleaning and before Temp/root filtering so chips never hold
// invalid "\C:\..." paths or leak Temp probe folders.
func TestMetaRecentCwdsNormalizesLeadingSlashWindowsPaths(t *testing.T) {
	eng := &metaEngine{stubEngine: &stubEngine{}, sessions: []protocol.SessionSummary{
		{CID: "a", CWD: "/C:/Users/alice", UpdatedMs: 300},
		{CID: "b", CWD: `\C:\Users\alice`, UpdatedMs: 250},
		{CID: "c", CWD: `C:\Users\alice`, UpdatedMs: 200},
		{CID: "d", CWD: "/C:/Users/alice/AppData/Local/Temp/probe-workspace", UpdatedMs: 400},
		{CID: "e", CWD: "/C:/", UpdatedMs: 350},
	}}
	meta := getMeta(t, metaServer(eng))

	want := filepath.Clean(`C:\Users\alice`)
	if len(meta.RecentCWDs) != 1 || meta.RecentCWDs[0] != want {
		t.Fatalf("recentCwds = %v, want [%q]", meta.RecentCWDs, want)
	}
	if meta.DefaultCWD != want {
		t.Fatalf("defaultCwd = %q, want %q", meta.DefaultCWD, want)
	}
}
