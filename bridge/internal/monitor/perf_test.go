package monitor

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

const perfCID = "11111111-2222-3333-4444-555555555555"

func turnLines(step int) string {
	pad := strings.Repeat("x", 900)
	return fmt.Sprintf("{\"step_index\":%d,\"type\":\"USER_INPUT\",\"content\":\"%s\"}\n", step, pad) +
		fmt.Sprintf("{\"step_index\":%d,\"type\":\"PLANNER_RESPONSE\",\"content\":\"%s\",\"input_tokens\":%d,\"cache_read_tokens\":%d,\"output_tokens\":50}\n",
			step, pad, 1000+step, 2000+step)
}

func writeTranscript(t *testing.T, turns int) (string, string) {
	t.Helper()
	gen := t.TempDir()
	path := filepath.Join(gen, "antigravity", "brain", perfCID, ".system_generated", "logs", "transcript.jsonl")
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	var b strings.Builder
	for i := 1; i <= turns; i++ {
		b.WriteString(turnLines(i))
	}
	if err := os.WriteFile(path, []byte(b.String()), 0o644); err != nil {
		t.Fatal(err)
	}
	return gen, path
}

func appendTurn(t *testing.T, path string, step int) {
	t.Helper()
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteString(turnLines(step)); err != nil {
		t.Fatal(err)
	}
	_ = f.Close()
	// mtime must move past the cached entry's millisecond.
	st, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	mt := st.ModTime().Add(2 * time.Millisecond)
	if err := os.Chtimes(path, mt, mt); err != nil {
		t.Fatal(err)
	}
}

// The incremental tail must produce exactly the full-parse snapshot after
// appends (including a partially written last line), and must fall back to
// a full read when the file is rewritten head-first.
func TestMonitorIncrementalTailMatchesFull(t *testing.T) {
	gen, path := writeTranscript(t, 50)
	m := New(gen, "agy.exe")
	snap1, _, err := m.Context(protocol.SourceDesktop, perfCID)
	if err != nil {
		t.Fatal(err)
	}
	if snap1.Turns != 50 {
		t.Fatalf("turns = %d, want 50", snap1.Turns)
	}

	appendTurn(t, path, 51)
	snap2, _, err := m.Context(protocol.SourceDesktop, perfCID)
	if err != nil {
		t.Fatal(err)
	}
	if snap2.Turns != 51 {
		t.Fatalf("after append turns = %d, want 51", snap2.Turns)
	}
	fresh := New(gen, "agy.exe")
	want, _, err := fresh.Context(protocol.SourceDesktop, perfCID)
	if err != nil {
		t.Fatal(err)
	}
	if snap2.Turns != want.Turns || snap2.TotalInput != want.TotalInput || snap2.TotalCacheRead != want.TotalCacheRead {
		t.Fatalf("incremental %+v != full %+v", snap2, want)
	}

	// Rewrite the head: the hash changes, so the next read is a full one.
	lines := turnLines(1) + turnLines(2)
	if err := os.WriteFile(path, []byte(lines), 0o644); err != nil {
		t.Fatal(err)
	}
	st, _ := os.Stat(path)
	mt := st.ModTime().Add(2 * time.Millisecond)
	_ = os.Chtimes(path, mt, mt)
	snap3, _, err := m.Context(protocol.SourceDesktop, perfCID)
	if err != nil {
		t.Fatal(err)
	}
	if snap3.Turns != 2 {
		t.Fatalf("after rewrite turns = %d, want 2 (full fallback)", snap3.Turns)
	}
}

// BenchmarkTranscriptMonitorIncremental: a 5000-turn (~10 MB) transcript,
// append one turn, read the snapshot. The tail path should stay well under
// a millisecond where the old full re-read+reparse cost ~10 ms+.
func BenchmarkTranscriptMonitorIncremental(b *testing.B) {
	gen, path := writeTranscriptB(b, 5000)
	m := New(gen, "agy.exe")
	if _, _, err := m.Context(protocol.SourceDesktop, perfCID); err != nil {
		b.Fatal(err)
	}
	step := 5000
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		step++
		appendTurnB(b, path, step)
		if _, _, err := m.Context(protocol.SourceDesktop, perfCID); err != nil {
			b.Fatal(err)
		}
	}
}

func writeTranscriptB(b *testing.B, turns int) (string, string) {
	b.Helper()
	gen := b.TempDir()
	path := filepath.Join(gen, "antigravity", "brain", perfCID, ".system_generated", "logs", "transcript.jsonl")
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		b.Fatal(err)
	}
	var sb strings.Builder
	for i := 1; i <= turns; i++ {
		sb.WriteString(turnLines(i))
	}
	if err := os.WriteFile(path, []byte(sb.String()), 0o644); err != nil {
		b.Fatal(err)
	}
	return gen, path
}

func appendTurnB(b *testing.B, path string, step int) {
	b.Helper()
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		b.Fatal(err)
	}
	if _, err := f.WriteString(turnLines(step)); err != nil {
		b.Fatal(err)
	}
	_ = f.Close()
	st, err := os.Stat(path)
	if err != nil {
		b.Fatal(err)
	}
	mt := st.ModTime().Add(2 * time.Millisecond)
	if err := os.Chtimes(path, mt, mt); err != nil {
		b.Fatal(err)
	}
}
