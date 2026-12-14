package acp

// Audit A03: transcript rewrite recognition. The reader used to trust
// (path, size, mtime) alone, so an equal-length rewrite (or a same-path
// replacement, or a growing rewrite that changed the already-consumed
// prefix) kept serving the OLD timeline forever. These tests rewrite
// real files under a live reader and demand a rebuild exactly when the
// consumed bytes changed — and no rebuild for touch/append.

import (
	"os"
	"strings"
	"testing"
	"time"
)

func mustTimeline(t *testing.T, r *transcriptReader) transcriptTimeline {
	t.Helper()
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	return tl
}

func timelineTexts(tl transcriptTimeline) []string {
	out := make([]string, 0, len(tl.Messages))
	for _, m := range tl.Messages {
		out = append(out, m.Text)
	}
	return out
}

func joinedTexts(tl transcriptTimeline) string {
	return strings.Join(timelineTexts(tl), "\n")
}

func readerResets(r *transcriptReader) uint64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.resets
}

// bumpMtime makes a rewrite visible to stat even when it lands inside
// the same millisecond as the previous write.
func bumpMtime(t *testing.T, path string) {
	t.Helper()
	st, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	future := st.ModTime().Add(2 * time.Second)
	if err := os.Chtimes(path, future, future); err != nil {
		t.Fatal(err)
	}
}

func rewriteFull(t *testing.T, gen, cid, body string) string {
	t.Helper()
	path := writeFullLogBody(t, gen, cid, body)
	bumpMtime(t, path)
	return path
}

func TestTranscriptEqualLengthRewrite(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, userRecord("你好")) +
		recordLine(t, plannerRecord(1, "", "第一版回答内容"))
	body2 := recordLine(t, userRecord("你好")) +
		recordLine(t, plannerRecord(1, "", "第二版回答内容"))
	if len(body1) != len(body2) {
		t.Fatalf("fixture bytes differ: %d vs %d (CJK must be equal-length)", len(body1), len(body2))
	}
	path := writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	if got := joinedTexts(mustTimeline(t, r)); !strings.Contains(got, "第一版回答内容") {
		t.Fatalf("prime read = %q, want 第一版回答内容", got)
	}
	resetsBefore := readerResets(r)

	rewriteFull(t, gen, fakeCID, body2)
	if st, err := os.Stat(path); err != nil || st.Size() != int64(len(body1)) {
		t.Fatalf("rewrite changed size: %v %v", st, err)
	}
	got := joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "第二版回答内容") || strings.Contains(got, "第一版回答内容") {
		t.Fatalf("equal-length rewrite not picked up: %q", got)
	}
	if readerResets(r) <= resetsBefore {
		t.Fatal("equal-length rewrite did not count as a reset")
	}
}

func TestTranscriptEqualLengthRewriteChangesBaseline(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, plannerRecord(1, "", "baseline-one")) +
		recordLine(t, plannerRecord(2, "", "baseline-two"))
	body2 := recordLine(t, plannerRecord(1, "", "baseline-ONE")) +
		recordLine(t, plannerRecord(2, "", "baseline-TWO"))
	if len(body1) != len(body2) {
		t.Fatalf("fixture bytes differ: %d vs %d", len(body1), len(body2))
	}
	writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	first, err := r.syncDelta(0, 0)
	if err != nil {
		t.Fatal(err)
	}
	if first.Reset {
		t.Fatal("first sync must not report a stale baseline")
	}

	rewriteFull(t, gen, fakeCID, body2)
	delta, err := r.syncDelta(first.Rev, first.Resets)
	if err != nil {
		t.Fatal(err)
	}
	if !delta.Reset {
		t.Fatal("equal-length rewrite must surface stale_baseline to baseline holders")
	}
	joined := joinedTexts(transcriptTimeline{Messages: delta.Messages})
	if !strings.Contains(joined, "baseline-ONE") || strings.Contains(joined, "baseline-one") {
		t.Fatalf("delta after rewrite = %q, want the new timeline whole", joined)
	}
}

func TestTranscriptReplacementAtSamePath(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, plannerRecord(1, "", "original-content"))
	body2 := recordLine(t, plannerRecord(1, "", "replaced-content"))
	if len(body1) != len(body2) {
		t.Fatalf("fixture bytes differ: %d vs %d", len(body1), len(body2))
	}
	path := writeFullLogBody(t, gen, fakeCID, body1)
	st1, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	r := newTestReader(t, gen, fakeCID)
	if got := joinedTexts(mustTimeline(t, r)); !strings.Contains(got, "original-content") {
		t.Fatalf("prime = %q", got)
	}
	resetsBefore := readerResets(r)

	// Same size AND same mtime, different bytes, different file identity:
	// size+mtime alone cannot tell this apart — the reader must notice
	// the replacement itself.
	sibling := path + ".sibling"
	if err := os.WriteFile(sibling, []byte(body2), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(sibling, st1.ModTime(), st1.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(sibling, path); err != nil {
		t.Fatal(err)
	}
	got := joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "replaced-content") || strings.Contains(got, "original-content") {
		t.Fatalf("same-path replacement not picked up: %q", got)
	}
	if readerResets(r) <= resetsBefore {
		t.Fatal("same-path replacement did not count as a reset")
	}
}

func TestTranscriptGrowingRewriteChangesPrefix(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, plannerRecord(1, "", "prefix-v1")) +
		recordLine(t, plannerRecord(2, "", "tail"))
	extra := recordLine(t, plannerRecord(3, "", "appended-after-rewrite"))
	body2 := recordLine(t, plannerRecord(1, "", "prefix-v2")) +
		recordLine(t, plannerRecord(2, "", "tail")) + extra
	writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	mustTimeline(t, r)
	resetsBefore := readerResets(r)

	rewriteFull(t, gen, fakeCID, body2)
	got := joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "prefix-v2") || strings.Contains(got, "prefix-v1") {
		t.Fatalf("growing rewrite prefix not picked up: %q", got)
	}
	if !strings.Contains(got, "appended-after-rewrite") {
		t.Fatalf("appended record missing after growing rewrite: %q", got)
	}
	if readerResets(r) <= resetsBefore {
		t.Fatal("growing rewrite did not count as a reset")
	}
}

func TestTranscriptTouchWithoutContentChange(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, plannerRecord(1, "", "stable-content"))
	path := writeFullLogBody(t, gen, fakeCID, body)
	r := newTestReader(t, gen, fakeCID)
	before := joinedTexts(mustTimeline(t, r))
	resetsBefore := readerResets(r)

	bumpMtime(t, path) // touch only: mtime moves, bytes do not
	after := joinedTexts(mustTimeline(t, r))
	if after != before {
		t.Fatalf("touch changed the timeline: %q vs %q", after, before)
	}
	if readerResets(r) != resetsBefore {
		t.Fatalf("touch caused a spurious rebuild (resets %d -> %d)", resetsBefore, readerResets(r))
	}
}

func TestTranscriptAppendStillIncremental(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, plannerRecord(1, "", "line-one"))
	path := writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	mustTimeline(t, r)
	resetsBefore := readerResets(r)

	appendBody(t, path, recordLine(t, plannerRecord(2, "", "line-two")))
	got := joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "line-one") || !strings.Contains(got, "line-two") {
		t.Fatalf("append = %q", got)
	}
	if readerResets(r) != resetsBefore {
		t.Fatalf("normal append triggered a rebuild (resets %d -> %d)", resetsBefore, readerResets(r))
	}
	r.mu.Lock()
	st, err := os.Stat(path)
	offset := r.offset
	r.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	if offset != st.Size() {
		t.Fatalf("offset %d != size %d after append", offset, st.Size())
	}
}

func TestTranscriptPartialLineAfterRewrite(t *testing.T) {
	gen := t.TempDir()
	line1 := recordLine(t, plannerRecord(1, "", "AAAA"))
	line2 := recordLine(t, plannerRecord(2, "", "BBBB"))
	body1 := line1 + line2
	// Equal total bytes, but the second record is cut mid-line (no \n).
	partial := strings.TrimSuffix(recordLine(t, plannerRecord(2, "", "CCCCC")), "\n")
	body2 := recordLine(t, plannerRecord(1, "", "DDDD")) + partial
	if len(body1) != len(body2) {
		t.Fatalf("fixture bytes differ: %d vs %d", len(body1), len(body2))
	}
	path := writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	mustTimeline(t, r)

	rewriteFull(t, gen, fakeCID, body2)
	got := joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "DDDD") {
		t.Fatalf("rewritten first line missing: %q", got)
	}
	if strings.Contains(got, "CCCCC") {
		t.Fatalf("partial line leaked into the timeline: %q", got)
	}
	// Completing the line (append the newline + a third record) must
	// surface both, with no duplication of the first line.
	appendBody(t, path, "\n"+recordLine(t, plannerRecord(3, "", "EEEEE")))
	got = joinedTexts(mustTimeline(t, r))
	if !strings.Contains(got, "CCCCC") || !strings.Contains(got, "EEEEE") {
		t.Fatalf("completed lines missing: %q", got)
	}
	if strings.Count(got, "DDDD") != 1 {
		t.Fatalf("first line duplicated after partial completion: %q", got)
	}
}

func TestTranscriptRewriteDoesNotDuplicateMessages(t *testing.T) {
	gen := t.TempDir()
	body1 := recordLine(t, plannerRecord(1, "", "keep-one")) +
		recordLine(t, plannerRecord(2, "", "keep-two"))
	body2 := recordLine(t, plannerRecord(1, "", "keep-ONE")) +
		recordLine(t, plannerRecord(2, "", "keep-TWO")) +
		recordLine(t, plannerRecord(3, "", "keep-three"))
	writeFullLogBody(t, gen, fakeCID, body1)
	r := newTestReader(t, gen, fakeCID)
	first, err := r.syncDelta(0, 0)
	if err != nil {
		t.Fatal(err)
	}

	rewriteFull(t, gen, fakeCID, body2)
	delta, err := r.syncDelta(first.Rev, first.Resets)
	if err != nil {
		t.Fatal(err)
	}
	if !delta.Reset {
		t.Fatal("rewrite must flag stale_baseline")
	}
	seen := map[int64]bool{}
	for _, m := range delta.Messages {
		if seen[m.Seq] {
			t.Fatalf("duplicate seq %d in rebuilt delta", m.Seq)
		}
		seen[m.Seq] = true
	}
	for seq := int64(1); seq <= delta.TotalSeq; seq++ {
		if !seen[seq] {
			t.Fatalf("seq %d missing from rebuilt delta (total %d)", seq, delta.TotalSeq)
		}
	}
	// And the reader's own timeline agrees with the delta it handed out.
	tl := mustTimeline(t, r)
	if len(tl.Messages) != len(delta.Messages) {
		t.Fatalf("timeline/delta disagree: %d vs %d messages", len(tl.Messages), len(delta.Messages))
	}
}
