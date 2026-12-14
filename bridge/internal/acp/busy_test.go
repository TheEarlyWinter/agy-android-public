package acp

// Phase 10, step 10.5.2 (plan 2A): the read-only "is the desktop app still
// working?" judgement. Every branch of InspectTranscriptBusy is pinned here,
// including the two shapes a real transcript.jsonl actually writes: a step that
// closes at its OWN index and a step whose result lands on the NEXT index.

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// busyNow is the "current" time of every pure-function test; transcripts are
// dated relative to it so the 15s write window is explicit, not incidental.
var busyNow = time.Date(2026, 12, 10, 7, 30, 0, 0, time.UTC)

// staleMtime is well outside BusyWriteWindow: only the records can make the
// transcript busy.
var staleMtime = busyNow.Add(-5 * time.Minute)

func recs(lines ...string) []byte {
	return []byte(strings.Join(lines, "\n") + "\n")
}

func TestInspectTranscriptBusyOwnWriteIsNeverExternal(t *testing.T) {
	// The bridge's own turn just wrote this transcript: RUNNING record, fresh
	// mtime, and yet nothing external is happening.
	tail := recs(
		`{"step_index":7,"source":"MODEL","type":"PLANNER_RESPONSE","status":"RUNNING"}`,
	)
	got := InspectTranscriptBusy(tail, busyNow, busyNow, true)
	if got.Busy {
		t.Fatalf("own write judged external busy: %s", got)
	}
	// Same bytes without the flag: busy, so the test above proves the flag.
	if !InspectTranscriptBusy(tail, busyNow, busyNow, false).Busy {
		t.Fatal("the same tail without ownSigMatches must read busy")
	}
}

func TestInspectTranscriptBusyRunningStep(t *testing.T) {
	tail := recs(
		`{"step_index":11,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"跑个命令"}`,
		`{"step_index":12,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"我来跑"}`,
		`{"step_index":13,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"Tool is running as a background task"}`,
	)
	got := InspectTranscriptBusy(tail, staleMtime, busyNow, false)
	if !got.Busy || got.Reason != BusyReasonRunningStep {
		t.Fatalf("running step not detected: %s", got)
	}
	if BusyReasonRunningStep != "desktop_running_step" {
		t.Fatalf("wire reason renamed: %s", BusyReasonRunningStep)
	}
}

func TestInspectTranscriptBusyStepClosedAtSameIndex(t *testing.T) {
	// The step reaches a terminal status at its own index: finished.
	tail := recs(
		`{"step_index":13,"source":"MODEL","type":"GENERIC","status":"RUNNING"}`,
		`{"step_index":13,"source":"MODEL","type":"GENERIC","status":"DONE","content":"done"}`,
	)
	if got := InspectTranscriptBusy(tail, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("closed step still busy: %s", got)
	}
}

func TestInspectTranscriptBusyStepClosedByNextStep(t *testing.T) {
	// This is what the host really writes: a background command reports
	// RUNNING at step N and its result lands at step N+1 as DONE. The old
	// RUNNING row stays in the file forever, so it must not pin the session
	// to "busy" for the rest of its life.
	tail := recs(
		`{"step_index":13,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"Tool is running as a background task"}`,
		`{"step_index":14,"source":"MODEL","type":"GENERIC","status":"DONE","content":"Command exited with code 0"}`,
		`{"step_index":15,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"好的"}`,
	)
	if got := InspectTranscriptBusy(tail, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("a step whose result already landed still reads busy: %s", got)
	}
	// CANCELED and ERROR close a step too.
	for _, status := range []string{"CANCELED", "ERROR"} {
		closed := recs(
			`{"step_index":21,"source":"MODEL","type":"GENERIC","status":"RUNNING"}`,
			`{"step_index":21,"source":"MODEL","type":"GENERIC","status":"`+status+`"}`,
		)
		if got := InspectTranscriptBusy(closed, staleMtime, busyNow, false); got.Busy {
			t.Fatalf("%s did not close the step: %s", status, got)
		}
	}
}

func TestInspectTranscriptBusyPendingToolCall(t *testing.T) {
	tail := recs(
		`{"step_index":41,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"检查一下","tool_calls":[{"name":"run_command","args":{"Command":"dir"}}]}`,
	)
	got := InspectTranscriptBusy(tail, staleMtime, busyNow, false)
	if !got.Busy || got.Reason != BusyReasonPendingTool {
		t.Fatalf("dangling tool_calls not detected: %s", got)
	}

	// The tool result lands: no longer pending.
	answered := recs(
		`{"step_index":41,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"run_command","args":{"Command":"dir"}}]}`,
		`{"step_index":42,"source":"MODEL","type":"GENERIC","status":"DONE","content":"Command exited with code 0"}`,
	)
	if got := InspectTranscriptBusy(answered, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("answered tool call still busy: %s", got)
	}

	// A planner answer with an empty tool_calls list is a finished reply.
	empty := recs(
		`{"step_index":43,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"都做完了","tool_calls":[]}`,
	)
	if got := InspectTranscriptBusy(empty, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("empty tool_calls read as pending work: %s", got)
	}
}

func TestInspectTranscriptBusySkipsSystemRecords(t *testing.T) {
	// SYSTEM_MESSAGE rows are bookkeeping: the last real record still decides.
	tail := recs(
		`{"step_index":51,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"search_web","args":{}}]}`,
		`{"step_index":51,"source":"SYSTEM","type":"SYSTEM_MESSAGE","status":"DONE","content":"reminder"}`,
	)
	got := InspectTranscriptBusy(tail, staleMtime, busyNow, false)
	if !got.Busy || got.Reason != BusyReasonPendingTool {
		t.Fatalf("system record hid the pending tool: %s", got)
	}

	// With the tool answered, a trailing system row is simply idle.
	idle := recs(
		`{"step_index":52,"source":"MODEL","type":"GENERIC","status":"DONE","content":"ok"}`,
		`{"step_index":52,"source":"SYSTEM","type":"SYSTEM_MESSAGE","status":"DONE","content":"reminder"}`,
	)
	if got := InspectTranscriptBusy(idle, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("idle session with a system row read busy: %s", got)
	}

	// A bookkeeping row at a higher index closes nothing: the command is still
	// running even though a reminder landed after it.
	running := recs(
		`{"step_index":53,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"Tool is running"}`,
		`{"step_index":54,"source":"SYSTEM","type":"SYSTEM_MESSAGE","status":"DONE","content":"提醒"}`,
	)
	if got := InspectTranscriptBusy(running, staleMtime, busyNow, false); got.Reason != BusyReasonRunningStep {
		t.Fatalf("system row closed a running step: %s", got)
	}
}

func TestInspectTranscriptBusyRecentWriteWindow(t *testing.T) {
	idle := recs(`{"step_index":60,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"答完了"}`)

	cases := []struct {
		name  string
		mtime time.Time
		busy  bool
	}{
		{"just now", busyNow, true},
		{"inside the window", busyNow.Add(-14 * time.Second), true},
		{"exactly on the edge", busyNow.Add(-BusyWriteWindow), true},
		{"past the window", busyNow.Add(-16 * time.Second), false},
		{"long idle", busyNow.Add(-10 * time.Minute), false},
		{"no mtime", time.Time{}, false},
	}
	for _, c := range cases {
		got := InspectTranscriptBusy(idle, c.mtime, busyNow, false)
		if got.Busy != c.busy {
			t.Fatalf("%s: busy=%v want %v (%s)", c.name, got.Busy, c.busy, got)
		}
		if c.busy && got.Reason != BusyReasonRecentWrite {
			t.Fatalf("%s: reason=%q", c.name, got.Reason)
		}
	}
	// The window is 15s, not the old 3s: this is the bug the whole step fixes.
	if BusyWriteWindow != 15*time.Second {
		t.Fatalf("write window = %v, want 15s", BusyWriteWindow)
	}
}

func TestInspectTranscriptBusyToleratesHalfLineJSON(t *testing.T) {
	// The 64 KiB read starts in the middle of a record, and the host may be
	// appending the last one right now. Both fragments must be ignored and the
	// complete records in between still decide.
	full := `{"step_index":13,"source":"MODEL","type":"GENERIC","status":"RUNNING"}`
	tail := []byte(
		"l_tokens\":245,\"tool_calls\":[{\"name\":\"read_file\"}]}\n" +
			`{"step_index":12,"source":"MODEL","type":"GENERIC","status":"DONE"}` + "\n" +
			full + "\n" +
			`{"step_index":14,"source":"MODEL","type":"GENERIC","sta`)
	got := InspectTranscriptBusy(tail, staleMtime, busyNow, false)
	if !got.Busy || got.Reason != BusyReasonRunningStep {
		t.Fatalf("half-line tail confused the reader: %s", got)
	}

	// Only fragments, nothing complete: idle, never a panic.
	junk := []byte("d_tokens\":1}\n{\"step_index\":9,\"type\":\"GEN")
	if got := InspectTranscriptBusy(junk, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("junk read as busy: %s", got)
	}

	// An empty tail is not a busy signal on its own.
	if got := InspectTranscriptBusy(nil, staleMtime, busyNow, false); got.Busy {
		t.Fatalf("empty tail read as busy: %s", got)
	}
	// But a fresh file with no records at all is still "just written".
	if got := InspectTranscriptBusy(nil, busyNow, busyNow, false); !got.Busy || got.Reason != BusyReasonRecentWrite {
		t.Fatalf("fresh empty transcript: %s", got)
	}
}

func TestInspectTranscriptBusyPrefersEarlierReasons(t *testing.T) {
	// Ordering is part of the contract: a RUNNING step outranks a dangling tool
	// call, which outranks the write window.
	tail := recs(
		`{"step_index":70,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"run_command","args":{}}]}`,
		`{"step_index":71,"source":"MODEL","type":"GENERIC","status":"RUNNING"}`,
	)
	if got := InspectTranscriptBusy(tail, busyNow, busyNow, false); got.Reason != BusyReasonRunningStep {
		t.Fatalf("reason precedence broken: %s", got)
	}
	tool := recs(`{"step_index":72,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"run_command","args":{}}]}`)
	if got := InspectTranscriptBusy(tool, busyNow, busyNow, false); got.Reason != BusyReasonPendingTool {
		t.Fatalf("tool call must outrank the write window: %s", got)
	}
}

func TestReadTranscriptTailCapsAtSixtyFourKiB(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "transcript.jsonl")

	filler := strings.Repeat(`{"step_index":1,"source":"MODEL","type":"GENERIC","status":"DONE"}`+"\n", 4000)
	last := `{"step_index":9999,"source":"MODEL","type":"GENERIC","status":"RUNNING"}`
	if err := os.WriteFile(path, []byte(filler+last), 0o600); err != nil {
		t.Fatal(err)
	}
	tail, mtime, err := ReadTranscriptTail(path)
	if err != nil {
		t.Fatalf("ReadTranscriptTail: %v", err)
	}
	if len(tail) != BusyTailLimit {
		t.Fatalf("tail = %d bytes, want the %d cap", len(tail), BusyTailLimit)
	}
	if BusyTailLimit != 64<<10 {
		t.Fatalf("tail cap = %d, want 64 KiB", BusyTailLimit)
	}
	if !strings.HasSuffix(string(tail), last) {
		t.Fatal("tail did not end at the file's end")
	}
	if time.Since(mtime) > time.Minute {
		t.Fatalf("mtime not reported: %v", mtime)
	}

	// A small transcript comes back whole.
	small := filepath.Join(dir, "small.jsonl")
	if err := os.WriteFile(small, []byte(last+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	tail, _, err = ReadTranscriptTail(small)
	if err != nil || len(tail) != len(last)+1 {
		t.Fatalf("small tail = %d bytes (%v)", len(tail), err)
	}

	if _, _, err := ReadTranscriptTail(filepath.Join(dir, "missing.jsonl")); err == nil {
		t.Fatal("a missing transcript must report an error")
	}
}

// TestManagerDesktopBusyReadsItsOwnTranscript pins the manager-level wiring: the
// tail comes from the session's own transcript path, the bridge's registered
// turn masks an external verdict, and a missing transcript is simply idle.
func TestManagerDesktopBusyReadsItsOwnTranscript(t *testing.T) {
	m := NewManager(Options{GenDir: t.TempDir(), StateDir: t.TempDir(), IdleTimeout: time.Minute})
	t.Cleanup(m.Close)

	const cid = "abcdef00-1111-2222-3333-444444444444"
	if got := m.DesktopBusy(protocol.SourceDesktop, cid); got.Busy {
		t.Fatalf("missing transcript read busy: %s", got)
	}

	path := m.transcriptPath(protocol.SourceDesktop, cid)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	body := `{"step_index":5,"source":"MODEL","type":"GENERIC","status":"RUNNING"}` + "\n"
	if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	// Age the file out of the write window so only the record can decide.
	old := time.Now().Add(-time.Hour)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	got := m.DesktopBusy(protocol.SourceDesktop, cid)
	if !got.Busy || got.Reason != BusyReasonRunningStep {
		t.Fatalf("running step not seen by the manager: %s", got)
	}

	// A live bridge turn of our own masks it: this is our own work, not the
	// desktop's, so the send path must not queue behind itself.
	turn := m.RegisterPreparing(protocol.SourceDesktop, cid)
	if got := m.DesktopBusy(protocol.SourceDesktop, cid); got.Busy {
		t.Fatalf("own registered turn still read external busy: %s", got)
	}
	m.AbandonPreparing(protocol.SourceDesktop, cid, turn)
	if got := m.DesktopBusy(protocol.SourceDesktop, cid); got.Reason != BusyReasonRunningStep {
		t.Fatalf("busy should return once our turn is gone: %s", got)
	}

	// A signature that matches the bridge's own last write is masked too.
	s := m.session(protocol.SourceDesktop, cid)
	sig, err := m.currentSig(protocol.SourceDesktop, cid)
	if err != nil {
		t.Fatal(err)
	}
	s.recordBridgeWrite(sig)
	if got := m.DesktopBusy(protocol.SourceDesktop, cid); got.Busy {
		t.Fatalf("bridge-owned signature read external busy: %s", got)
	}

	// A step that got its result is idle again.
	if err := os.WriteFile(path, []byte(body+
		`{"step_index":6,"source":"MODEL","type":"GENERIC","status":"DONE","content":"ok"}`+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	if got := m.DesktopBusy(protocol.SourceDesktop, cid); got.Busy {
		t.Fatalf("closed step still busy: %s", got)
	}
}

// TestDesktopBusyLifecycleWithRealTranscript walks the sequence the queue
// depends on, against a transcript on disk and the real agent (the fake ACP
// process): busy while the host is writing, still busy right after its last
// write, idle once the write window lapses — and the refresh that then runs
// really does close the cached worker so the replay comes from disk.
func TestDesktopBusyLifecycleWithRealTranscript(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	closeOut := filepath.Join(t.TempDir(), "closes.txt")
	m := externalTestManager(t, rec, gen, "ACP_FAKE_CLOSE_OUT="+closeOut)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// A step of a background command is running right now.
	path := writeTranscript(t, gen, fakeCID,
		`{"step_index":1,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"跑个后台任务"}`+"\n"+
			`{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"run_command","args":{"Command":"sleep 54"}}]}`+"\n"+
			`{"step_index":3,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"Tool is running as a background task"}`+"\n")
	// Open the session once so a cached worker exists (that is what the reload
	// has to close before replaying from disk).
	if _, err := m.History(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("initial history: %v", err)
	}
	got := m.DesktopBusy(protocol.SourceDesktop, fakeCID)
	if !got.Busy || got.Reason != BusyReasonRunningStep {
		t.Fatalf("running background step = %s", got)
	}

	// The result lands and the host stops writing; the file is still inside the
	// 15s window, so a send right now would still be a collision.
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteString(`{"step_index":4,"source":"MODEL","type":"GENERIC","status":"DONE","content":"Command exited with code 0"}` + "\n"); err != nil {
		t.Fatal(err)
	}
	f.Close()
	got = m.DesktopBusy(protocol.SourceDesktop, fakeCID)
	if !got.Busy || got.Reason != BusyReasonRecentWrite {
		t.Fatalf("fresh write should read recent_write: %s", got)
	}

	// Past the window with nothing outstanding: idle, so the queue may fire.
	aged := time.Now().Add(-2 * BusyWriteWindow)
	if err := os.Chtimes(path, aged, aged); err != nil {
		t.Fatal(err)
	}
	if got := m.DesktopBusy(protocol.SourceDesktop, fakeCID); got.Busy {
		t.Fatalf("settled transcript still busy: %s", got)
	}

	// And the pre-dispatch refresh delivers the settled card — through the
	// transcript reader, which needs no worker to close and no replay (v1.3.1;
	// the close+load pair here was the 3.6s this phase removes).
	added, _, _, changed, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("refresh: %v", err)
	}
	if !changed || len(added) == 0 {
		t.Fatalf("refresh reported no change (added=%d)", len(added))
	}
	settled := false
	for _, msg := range added {
		if msg.Tool != nil && msg.Tool.Status == "completed" {
			settled = true
		}
	}
	if !settled {
		t.Fatalf("refresh did not deliver the finished tool: %+v", added)
	}
	if b, _ := os.ReadFile(closeOut); len(b) != 0 {
		t.Fatalf("the read path closed a worker: %q", b)
	}
}
