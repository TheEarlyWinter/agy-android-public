package server

// Review fix 4: the broadcast cursor is separate from any single reader.
// An HTTP history fetch (full tail, tail-limited, or an upward page) must
// never mark rows as delivered to subscribers; the watcher/refresh path
// re-delivers them (the phone dedupes by seq/id) so every subscriber —
// not just the reader who happened to fetch first — receives the update.

import (
	"context"
	"io"
	"log"
	"os"
	"path/filepath"
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

func broadcastCursorSetup(t *testing.T, body string) (*acp.Manager, *Server, string) {
	t.Helper()
	gen := t.TempDir()
	path := writeWSLog(t, gen, body)
	mgr := acp.NewManager(acp.Options{Exe: filepath.Join(t.TempDir(), "no-agy"), GenDir: gen, StateDir: t.TempDir(), Logger: log.New(io.Discard, "", 0)})
	t.Cleanup(mgr.Close)
	srv := New(Config{Engine: mgr, GenDir: gen, Logger: log.New(io.Discard, "", 0)})
	srv.syncPoll = 10 * time.Millisecond
	srv.syncDebounce = time.Millisecond
	return mgr, srv, path
}

func startWatcher(t *testing.T, srv *Server) *wsClient {
	t.Helper()
	c := newFakeClient(srv)
	key := string(protocol.SourceDesktop) + "|" + wsTranscriptCID
	c.subs[key] = true
	c.syncTicks[key] = true
	srv.hub.add(c)
	t.Cleanup(func() { srv.hub.remove(c); c.close() })
	go srv.syncWatcher(c, key, protocol.SourceDesktop, wsTranscriptCID)
	return c
}

func TestReviewHistoryReadMustNotConsumeOtherSubscribersDelta(t *testing.T) {
	gen := t.TempDir()
	initial := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "hello"})
	path := writeWSLog(t, gen, initial)
	mgr := acp.NewManager(acp.Options{Exe: filepath.Join(t.TempDir(), "no-agy"), GenDir: gen, StateDir: t.TempDir(), Logger: log.New(io.Discard, "", 0)})
	defer mgr.Close()
	// Subscriber A's existing timeline is current.
	if _, _, _, _, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID); err != nil {
		t.Fatal(err)
	}
	appendWSLog(t, path, wsRecordLine(t, map[string]any{"step_index": 1, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "new reply"}))
	// An independent HTTP history reader B reaches the new tail first.
	page, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{})
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("reader B sees %d messages", len(page.Messages))
	srv := New(Config{Engine: mgr, GenDir: gen, Logger: log.New(io.Discard, "", 0)})
	srv.syncPoll = 10 * time.Millisecond
	srv.syncDebounce = time.Millisecond
	c := newFakeClient(srv)
	defer c.close()
	key := string(protocol.SourceDesktop) + "|" + wsTranscriptCID
	c.subs[key] = true
	c.syncTicks[key] = true
	srv.hub.add(c)
	defer srv.hub.remove(c)
	go srv.syncWatcher(c, key, protocol.SourceDesktop, wsTranscriptCID)
	frames := drainFrames(c, 150*time.Millisecond)
	if len(framesOfType(frames, protocol.ServerHistorySync)) == 0 {
		t.Fatal("HTTP history read consumed the global sync cursor: subscriber A receives no update")
	}
}

func TestBroadcastCursorReachesEverySubscriberAfterHTTPRead(t *testing.T) {
	body := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "hello"})
	mgr, srv, path := broadcastCursorSetup(t, body)
	if _, _, _, _, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID); err != nil {
		t.Fatal(err)
	}
	a := startWatcher(t, srv)
	b := startWatcher(t, srv)
	drainFrames(a, 60*time.Millisecond)
	drainFrames(b, 60*time.Millisecond)

	appendWSLog(t, path, wsRecordLine(t, map[string]any{"step_index": 1, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "for everyone"}))
	// An HTTP reader (neither subscriber) fetches the new tail first.
	if _, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{}); err != nil {
		t.Fatal(err)
	}
	for name, c := range map[string]*wsClient{"A": a, "B": b} {
		frames := drainFrames(c, 300*time.Millisecond)
		syncs := framesOfType(frames, protocol.ServerHistorySync)
		if len(syncs) == 0 {
			t.Fatalf("subscriber %s received no history_sync after HTTP read", name)
		}
		found := false
		for _, m := range syncs[0].Messages {
			if m.Text == "for everyone" {
				found = true
			}
		}
		if !found {
			t.Fatalf("subscriber %s sync lacked the new reply: %+v", name, syncs[0].Messages)
		}
	}
}

func TestBroadcastCursorToolInPlaceUpdateSurvivesHTTPRead(t *testing.T) {
	body := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "run it"}) +
		wsRecordLine(t, map[string]any{
			"step_index": 1, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
			"tool_calls": []any{map[string]any{"name": "run_command", "args": map[string]any{"CommandLine": "pnpm test"}}},
		})
	mgr, srv, path := broadcastCursorSetup(t, body)
	if _, _, _, _, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID); err != nil {
		t.Fatal(err)
	}
	c := startWatcher(t, srv)
	drainFrames(c, 60*time.Millisecond)

	// The tool finishes in place (same Seq, revision bump).
	appendWSLog(t, path, wsRecordLine(t, map[string]any{
		"step_index": 2, "source": "MODEL", "type": "GENERIC", "status": "DONE",
		"content": "Created At: 2026-12-09T18:00:00+08:00\nCompleted At: 2026-12-09T18:00:00+08:00\ntests passed",
	}))
	page, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{})
	if err != nil {
		t.Fatal(err)
	}
	sawDoneInPage := false
	for _, m := range page.Messages {
		if m.Tool != nil && m.Tool.Status == "completed" {
			sawDoneInPage = true
		}
	}
	if !sawDoneInPage {
		t.Fatalf("HTTP reader did not see the completed tool: %+v", page.Messages)
	}
	frames := drainFrames(c, 300*time.Millisecond)
	syncs := framesOfType(frames, protocol.ServerHistorySync)
	if len(syncs) == 0 {
		t.Fatal("subscriber never received the in-place tool update after HTTP read")
	}
	updated := false
	for _, m := range syncs[0].Messages {
		if m.Tool != nil && m.Tool.Status == "completed" && m.Seq == 2 {
			updated = true
		}
	}
	if !updated {
		t.Fatalf("sync frame lacked the completed tool update at seq 2: %+v", syncs[0].Messages)
	}
}

func TestBroadcastCursorStaleBaselineSurvivesHTTPRead(t *testing.T) {
	body := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "hello"}) +
		wsRecordLine(t, map[string]any{"step_index": 1, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "first answer"}) +
		wsRecordLine(t, map[string]any{"step_index": 2, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "second answer"})
	mgr, srv, path := broadcastCursorSetup(t, body)
	if _, _, _, _, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID); err != nil {
		t.Fatal(err)
	}
	c := startWatcher(t, srv)
	drainFrames(c, 60*time.Millisecond)

	appendWSLog(t, path, wsRecordLine(t, map[string]any{"step_index": 3, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "third answer"}))
	if _, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{}); err != nil {
		t.Fatal(err)
	}
	// The file is truncated and rewritten shorter behind the bridge.
	rewritten := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "fresh start"})
	if err := os.WriteFile(path, []byte(rewritten), 0o644); err != nil {
		t.Fatal(err)
	}
	frames := drainFrames(c, 400*time.Millisecond)
	syncs := framesOfType(frames, protocol.ServerHistorySync)
	staleSeen := false
	for _, f := range syncs {
		if f.StaleBaseline {
			staleSeen = true
		}
	}
	if !staleSeen {
		t.Fatalf("subscriber never received the stale_baseline rebuild: %+v", syncs)
	}
}

func TestBroadcastCursorUpwardPageReadDoesNotConsume(t *testing.T) {
	body := wsRecordLine(t, map[string]any{"step_index": 0, "type": "USER_INPUT", "source": "USER_EXPLICIT", "status": "DONE", "content": "hello"})
	mgr, _, path := broadcastCursorSetup(t, body)
	if _, _, _, _, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID); err != nil {
		t.Fatal(err)
	}
	appendWSLog(t, path, wsRecordLine(t, map[string]any{"step_index": 1, "type": "PLANNER_RESPONSE", "source": "MODEL", "status": "DONE", "content": "newer tail"}))
	// Upward page ending before the new row (and a 1-row tail fetch) are reads.
	page1, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{BeforeSeq: 2})
	if err != nil {
		t.Fatal(err)
	}
	for _, m := range page1.Messages {
		if m.Text == "newer tail" {
			t.Fatalf("upward page unexpectedly included the tail row: %+v", page1.Messages)
		}
	}
	if _, err := mgr.HistoryQuery(context.Background(), protocol.SourceDesktop, wsTranscriptCID, acp.HistoryQuery{Limit: 1}); err != nil {
		t.Fatal(err)
	}
	// The broadcast refresh must still deliver the new row.
	added, _, _, changed, _, err := mgr.RefreshIfExternalChanged(context.Background(), protocol.SourceDesktop, wsTranscriptCID)
	if err != nil || !changed {
		t.Fatalf("refresh after paging reads = changed:%v err:%v", changed, err)
	}
	found := false
	for _, m := range added {
		if m.Text == "newer tail" {
			found = true
		}
	}
	if !found {
		t.Fatalf("refresh lost the new tail row after paging reads: %+v", added)
	}
}
