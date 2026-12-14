package acp

// Phase 8: the bridge must notice when the desktop app writes to
// transcript.jsonl behind the cached worker's back, close that worker
// (~6ms on the real agent) and replay from disk — while never mistaking
// the phone's own turns for external activity, and while answering an
// unchanged history query from the snapshot instead of a ~660ms replay.

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

func externalTestManager(t *testing.T, rec *recorder, gen string, extraEnv ...string) *Manager {
	t.Helper()
	env := append([]string{"ACP_FAKE_HELPER=1"}, extraEnv...)
	m := NewManager(Options{
		Exe:         os.Args[0],
		GenDir:      gen,
		StateDir:    t.TempDir(),
		IdleTimeout: time.Minute,
		Env:         env,
	})
	m.SetSink(rec.emit)
	t.Cleanup(m.Close)
	return m
}

func writeTranscript(t *testing.T, gen, cid, body string) string {
	t.Helper()
	dir := filepath.Join(gen, "antigravity", "brain", cid, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "transcript.jsonl")
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func countLines(t *testing.T, path string) int {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil || len(b) == 0 {
		return 0
	}
	return strings.Count(strings.TrimRight(string(b), "\n"), "\n") + 1
}

func TestExternalChangeReadsTranscriptWithoutACP(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	closeOut := filepath.Join(t.TempDir(), "closes.txt")
	loadOut := filepath.Join(t.TempDir(), "loads.txt")
	m := externalTestManager(t, rec, gen,
		"ACP_FAKE_CLOSE_OUT="+closeOut, "ACP_FAKE_LOAD_OUT="+loadOut)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// v1.3.1: a session with a transcript is served by the reader, so an
	// external write is delivered as an incremental read — no session/close,
	// no session/load replay (that pair cost 3.6s on a long session and is
	// what the phase exists to remove).
	path := writeTranscript(t, gen, fakeCID, recordLine(t, userRecord("第一句")))
	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("initial history: %v", err)
	}
	if hist.TimelineVersion != protocol.TimelineVersionTranscript {
		t.Fatalf("timeline version = %d, want %d", hist.TimelineVersion, protocol.TimelineVersionTranscript)
	}
	prevTotal := hist.TotalSeq
	if prevTotal == 0 {
		t.Fatalf("initial history has no seq cursor: %+v", hist.Messages)
	}
	// Review fix 4: the HTTP history read above served ONE reader, so it
	// must not mark the broadcast cursor delivered — ExternalChanged (the
	// watcher's gate) stays true until a broadcast refresh hands the delta
	// to subscribers. Baseline the broadcast cursor the way the watcher
	// would, then the unchanged disk is quiet again.
	if _, _, _, _, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("broadcast baseline refresh: %v", err)
	}
	if m.ExternalChanged(protocol.SourceDesktop, fakeCID) {
		t.Fatal("unchanged transcript reported as externally changed after broadcast baseline")
	}

	// The desktop app appends behind the bridge's back.
	appendBody(t, path, recordLine(t, plannerRecord(1, "", "电脑端新回复")))
	stamp := time.Now().Add(2 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}
	if !m.ExternalChanged(protocol.SourceDesktop, fakeCID) {
		t.Fatal("external write not detected")
	}

	added, total, lastAssistant, changed, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("refresh: %v", err)
	}
	if !changed {
		t.Fatal("refresh reported no change after an external write")
	}
	if lastAssistant == 0 {
		t.Fatal("lastAssistantAt did not advance with the external reply")
	}
	if total <= prevTotal {
		t.Fatalf("totalSeq %d did not advance past %d", total, prevTotal)
	}
	found := false
	for _, msg := range added {
		if strings.Contains(messageText(msg), "电脑端新回复") {
			found = true
		}
		if msg.Seq <= prevTotal {
			t.Fatalf("added message seq %d not past previous total %d", msg.Seq, prevTotal)
		}
	}
	if !found {
		t.Fatalf("refresh did not surface the disk-side reply: %+v", added)
	}
	if b, _ := os.ReadFile(closeOut); len(b) != 0 {
		t.Fatalf("the read path called session/close: %q", b)
	}
	if b, _ := os.ReadFile(loadOut); len(b) != 0 {
		t.Fatalf("the read path replayed through session/load: %q", b)
	}

	// A second refresh with no further disk movement is a cheap no-op.
	added2, _, _, changed2, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil || changed2 || len(added2) != 0 {
		t.Fatalf("second refresh = changed:%v added:%d err:%v", changed2, len(added2), err)
	}
}

func TestHistoryReadsTranscriptWithoutACP(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	loadOut := filepath.Join(t.TempDir(), "loads.txt")
	closeOut := filepath.Join(t.TempDir(), "closes.txt")
	m := externalTestManager(t, rec, gen,
		"ACP_FAKE_LOAD_OUT="+loadOut, "ACP_FAKE_CLOSE_OUT="+closeOut)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	path := writeTranscript(t, gen, fakeCID,
		recordLine(t, userRecord("第一句"))+recordLine(t, plannerRecord(1, "", "第一答"))+
			recordLine(t, userRecord("第二句"))+recordLine(t, plannerRecord(3, "", "第二答")))
	first, err := m.HistoryQuery(ctx, protocol.SourceDesktop, fakeCID, HistoryQuery{})
	if err != nil {
		t.Fatalf("first history: %v", err)
	}
	if len(first.Messages) != 4 || first.TimelineVersion != protocol.TimelineVersionTranscript {
		t.Fatalf("first history = %d msgs, version %d", len(first.Messages), first.TimelineVersion)
	}
	if n := countLines(t, loadOut); n != 0 {
		t.Fatalf("history replayed through ACP: loads = %d", n)
	}

	// Unchanged disk: the same timeline, still no ACP.
	second, err := m.HistoryQuery(ctx, protocol.SourceDesktop, fakeCID, HistoryQuery{})
	if err != nil {
		t.Fatalf("second history: %v", err)
	}
	if len(second.Messages) != len(first.Messages) || second.TotalSeq != first.TotalSeq {
		t.Fatalf("second history changed the timeline: %d -> %d", len(first.Messages), len(second.Messages))
	}
	if n := countLines(t, loadOut); n != 0 {
		t.Fatalf("unchanged history replayed anyway: loads = %d", n)
	}

	// External write: the next fetch simply reads it, no close, no load.
	appendBody(t, path, recordLine(t, plannerRecord(5, "", "电脑端新回复")))
	stamp := time.Now().Add(2 * time.Second)
	_ = os.Chtimes(path, stamp, stamp)

	third, err := m.HistoryQuery(ctx, protocol.SourceDesktop, fakeCID, HistoryQuery{})
	if err != nil {
		t.Fatalf("third history: %v", err)
	}
	if len(third.Messages) != 5 {
		t.Fatalf("external write not in history: %d msgs", len(third.Messages))
	}
	if indexOfMessage(third.Messages, "电脑端新回复") < 0 {
		t.Fatalf("history after external write lost the new reply: %+v", third.Messages)
	}
	if n := countLines(t, loadOut); n != 0 {
		t.Fatalf("external write replayed through ACP: loads = %d", n)
	}
	if b, _ := os.ReadFile(closeOut); len(b) != 0 {
		t.Fatalf("external write closed the worker: %q", b)
	}
}

func TestBridgeOwnTurnIsNeverExternal(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	path := writeTranscript(t, gen, fakeCID, "seed\n")
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	done, perm := startTurn(t, m, rec, "你好")
	finishTurn(t, m, rec, perm, done)

	// The turn's own disk state was recorded as the bridge signature.
	if m.ExternalChanged(protocol.SourceDesktop, fakeCID) {
		t.Fatal("bridge's own turn marked externally changed")
	}
	if m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 3*time.Second) {
		t.Fatal("bridge's own recent write reported as external activity")
	}
	if m.LastBridgeWriteAt(protocol.SourceDesktop, fakeCID) == 0 {
		t.Fatal("bridge write time was not recorded")
	}

	// A genuinely new external append flips both signals.
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.WriteString("desktop\n")
	f.Close()
	if !m.ExternalChanged(protocol.SourceDesktop, fakeCID) {
		t.Fatal("external append after a bridge turn not detected")
	}
	if !m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 3*time.Second) {
		t.Fatal("recent external append not reported active")
	}

	// While a bridge turn runs, nothing counts as external.
	s := m.session(protocol.SourceDesktop, fakeCID)
	s.busy.Store(true)
	if m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 3*time.Second) {
		t.Fatal("busy session reported external activity")
	}
	s.busy.Store(false)
}

func TestExternalActiveRecentlyWindow(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	path := writeTranscript(t, gen, fakeCID, "seed\n")

	old := time.Now().Add(-time.Hour)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	if m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 3*time.Second) {
		t.Fatal("hour-old transcript reported recently active")
	}
	now := time.Now()
	if err := os.Chtimes(path, now, now); err != nil {
		t.Fatal(err)
	}
	if !m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 3*time.Second) {
		t.Fatal("just-written transcript not reported active")
	}
	if m.ExternalActiveRecently(protocol.SourceDesktop, fakeCID, 0) {
		t.Fatal("zero window still reported activity")
	}
}
