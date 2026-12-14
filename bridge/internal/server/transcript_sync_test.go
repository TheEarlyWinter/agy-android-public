package server

// v1.3.1 sub-second sync, end to end through the WS layer.
//
// The point of the phase is that a desktop write reaches the phone in a few
// hundred milliseconds WITHOUT a session/close + session/load replay. This test
// runs against a real acp.Manager over a real transcript on disk and an `agy`
// that does not exist, so any attempt to touch ACP would fail loudly instead of
// faking success: the frame arriving at all proves the read path served it.

import (
	"encoding/json"
	"io"
	"log"
	"os"
	"path/filepath"
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

const wsTranscriptCID = "9f000000-1111-2222-3333-444444444444"

func writeWSLog(t *testing.T, gen, body string) string {
	t.Helper()
	dir := filepath.Join(gen, "antigravity", "brain", wsTranscriptCID, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "transcript.jsonl")
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func wsRecordLine(t *testing.T, rec map[string]any) string {
	t.Helper()
	b, err := json.Marshal(rec)
	if err != nil {
		t.Fatal(err)
	}
	return string(b) + "\n"
}

func appendWSLog(t *testing.T, path, body string) {
	t.Helper()
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteString(body); err != nil {
		t.Fatal(err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestWsSubSecondTranscriptSync(t *testing.T) {
	gen := t.TempDir()
	// A turn whose tool is still running: the update the phone must receive is
	// that same card going green, i.e. an in-place update with no new Seq.
	body := wsRecordLine(t, map[string]any{
		"step_index": 0, "source": "USER_EXPLICIT", "type": "USER_INPUT", "status": "DONE",
		"created_at": "2026-12-09T10:00:00Z", "content": "<USER_REQUEST>\n跑个测试\n</USER_REQUEST>",
	}) + wsRecordLine(t, map[string]any{
		"step_index": 1, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
		"created_at": "2026-12-09T10:00:01Z",
		"tool_calls": []any{map[string]any{
			"name": "run_command", "args": map[string]any{"CommandLine": "pnpm test"},
		}},
	})
	path := writeWSLog(t, gen, body)

	mgr := acp.NewManager(acp.Options{
		// No such executable: any ACP attempt fails instead of silently
		// succeeding, which is what makes "zero ACP" a real assertion.
		Exe:         filepath.Join(t.TempDir(), "no-such-agy"),
		GenDir:      gen,
		StateDir:    t.TempDir(),
		IdleTimeout: time.Minute,
		Logger:      log.New(io.Discard, "", 0),
	})
	t.Cleanup(mgr.Close)

	// Production cadences on purpose: the test measures what ships (250ms poll,
	// 200ms settle, 1s ceiling), it does not shrink them.
	srv := New(Config{
		Engine: mgr, GenDir: gen, AppName: "test", Version: "test",
		Logger: log.New(io.Discard, "", 0), HostName: "test",
	})

	c := newFakeClient(srv)
	key := string(protocol.SourceDesktop) + "|" + wsTranscriptCID
	c.subs[key] = true
	c.syncTicks[key] = true
	srv.hub.add(c)
	defer srv.hub.remove(c)
	defer c.close()

	go srv.syncWatcher(c, key, protocol.SourceDesktop, wsTranscriptCID)

	// The first tick announces the timeline that already exists; consume it so
	// the measurement below is only about the appended record.
	primed := drainFrames(c, 900*time.Millisecond)
	if len(framesOfType(primed, protocol.ServerHistorySync)) == 0 {
		t.Fatalf("watcher never primed the session: %v", primed)
	}
	drainFrames(c, 300*time.Millisecond) // let the ticker settle

	// The host finishes the tool.
	start := time.Now()
	appendWSLog(t, path, wsRecordLine(t, map[string]any{
		"step_index": 2, "source": "MODEL", "type": "GENERIC", "status": "DONE",
		"created_at": "2026-12-09T10:00:02Z",
		"content":    "Created At: 2026-12-09T18:00:00+08:00\nCompleted At: 2026-12-09T18:00:00+08:00\ntests passed",
	}))

	// Deadline: the plan's < 600ms, measured from the write to the frame.
	deadline := time.After(600 * time.Millisecond)
	var syncs []protocol.ServerFrame
collect:
	for {
		select {
		case f := <-c.send:
			if f.Type == protocol.ServerHistorySync {
				syncs = append(syncs, f)
				break collect
			}
		case <-deadline:
			break collect
		}
	}
	elapsed := time.Since(start)
	if len(syncs) == 0 {
		t.Fatalf("no history_sync within 600ms of the write (waited %v)", elapsed)
	}
	frame := syncs[0]
	if frame.TimelineVersion != protocol.TimelineVersionTranscript {
		t.Fatalf("frame timeline version = %d, want %d", frame.TimelineVersion, protocol.TimelineVersionTranscript)
	}
	// An in-place update adds no message: the timeline is still the user line
	// plus the tool card.
	if frame.TotalSeq != 2 {
		t.Fatalf("frame TotalSeq = %d, want 2", frame.TotalSeq)
	}
	var updated *protocol.Message
	for i := range frame.Messages {
		if frame.Messages[i].Tool != nil {
			updated = &frame.Messages[i]
		}
	}
	if updated == nil {
		t.Fatalf("frame carried no tool update: %+v", frame.Messages)
	}
	if updated.Tool.Status != "completed" {
		t.Fatalf("tool status = %q, want completed", updated.Tool.Status)
	}
	if updated.Seq != 2 {
		t.Fatalf("in-place update changed Seq: %d", updated.Seq)
	}
	if updated.Tool.Output == "" || updated.Tool.Output[:3] != "tes" {
		t.Fatalf("tool output = %q (banner must be stripped)", updated.Tool.Output)
	}
	t.Logf("tool update reached the phone %v after the write", elapsed)

	// A second write of a NEW message must also arrive promptly, proving the
	// channel is not one-shot.
	start = time.Now()
	appendWSLog(t, path, wsRecordLine(t, map[string]any{
		"step_index": 3, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
		"created_at": "2026-12-09T10:00:03Z", "content": "都通过了",
	}))
	deadline = time.After(600 * time.Millisecond)
	syncs = nil
	for {
		select {
		case f := <-c.send:
			if f.Type == protocol.ServerHistorySync {
				syncs = append(syncs, f)
				goto done
			}
		case <-deadline:
			goto done
		}
	}
done:
	if len(syncs) == 0 {
		t.Fatalf("no history_sync for the new reply within 600ms (%v)", time.Since(start))
	}
	if syncs[0].TotalSeq != 3 {
		t.Fatalf("second frame TotalSeq = %d, want 3", syncs[0].TotalSeq)
	}
	t.Logf("new reply reached the phone %v after the write", time.Since(start))
}
