package acp

// The phase-11 rework: the audit's three blockers and the risks around them.
//
// Every fixture is a record shape measured on this machine's transcripts
// (153 sessions, 49,143 lines), not an invented one, and nothing here writes
// outside t.TempDir().

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// toolResultRecord is a VIEW_FILE / LIST_DIRECTORY / GENERIC row: a tool
// result, whichever type the host happened to call it.
func toolResultRecord(typ string, step int, status, content string) map[string]any {
	return map[string]any{
		"step_index": step, "source": "MODEL", "type": typ, "status": status,
		"created_at": "2026-12-09T10:00:03Z", "content": content,
	}
}

// realViewFileBody is the exact header shape the CLI host writes (measured on
// brain/061986c8-.../transcript_full.jsonl line 6).
func realViewFileBody() string {
	return "Created At: 2026-08-11T10:28:03+08:00\n" +
		"Completed At: 2026-08-11T10:28:04+08:00\n" +
		"File Path: `file:///C:/Users/x/.gemini/antigravity/builtin/skills/antigravity_guide/SKILL.md`\n" +
		"Total Lines: 55\n" +
		"Total Bytes: 2955\n" +
		"Showing lines 1 to 55\n\n" +
		"1 | # antigravity guide\n2 | \n3 | body\n"
}

func realListDirBody() string {
	return "Created At: 2026-08-11T10:28:06+08:00\n" +
		"Completed At: 2026-08-11T10:28:06+08:00\n" +
		"{\"name\":\"hooks.md\",\"sizeBytes\":\"10421\"}\n" +
		"{\"name\":\"rules.md\",\"sizeBytes\":\"1063\"}\n"
}

// TestTranscriptViewAndListRowsSettleTheirCard is blocker M3.
//
// VIEW_FILE and LIST_DIRECTORY rows used to be dropped whole: the card that
// issued the call stayed on "running" with no output forever, and because its
// slot stayed open, matchSlot's fallback could hand the NEXT result to it —
// one tool's output printed under another tool's title.
func TestTranscriptViewAndListRowsSettleTheirCard(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, userRecord("看看规范")) +
		// step 1: view_file → its result is written as VIEW_FILE at step 2.
		recordLine(t, plannerRecord(1, "", "", toolCall("view_file", map[string]any{
			"AbsolutePath": "C:\\builtin\\skills\\antigravity_guide\\SKILL.md",
		}))) +
		recordLine(t, toolResultRecord("VIEW_FILE", 2, "DONE", realViewFileBody())) +
		// step 3: list_dir → LIST_DIRECTORY at step 4.
		recordLine(t, plannerRecord(3, "", "", toolCall("list_dir", map[string]any{
			"DirectoryPath": "C:\\builtin\\skills\\agy-customizations\\docs",
		}))) +
		recordLine(t, toolResultRecord("LIST_DIRECTORY", 4, "DONE", realListDirBody())) +
		// A bookkeeping row with no content at all: it must produce nothing.
		recordLine(t, map[string]any{
			"step_index": 5, "source": "SYSTEM", "type": "CONVERSATION_HISTORY",
			"status": "DONE", "created_at": "2026-12-09T10:00:04Z",
		}) +
		// step 6: a normal tool whose GENERIC result must land on ITS card, not
		// on one of the two cards above.
		recordLine(t, plannerRecord(6, "", "", toolCall("read_file", map[string]any{
			"Path": "C:\\work\\notes.md",
		}))) +
		recordLine(t, genericRecord(7, "DONE", "Created At: x\nCompleted At: y\nnotes body"))
	writeLogBody(t, gen, fakeCID, body)

	r := newTestReader(t, gen, fakeCID)
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	tools := toolMessages(tl.Messages)
	if len(tools) != 3 {
		t.Fatalf("tool cards = %d, want 3 (conversation_history must add none): %+v", len(tools), tl.Messages)
	}
	for i, m := range tools {
		if m.Tool.Status != "completed" {
			t.Fatalf("card %d (%s) status = %q, want completed", i, m.Tool.Title, m.Tool.Status)
		}
		if strings.TrimSpace(m.Tool.Output) == "" {
			t.Fatalf("card %d (%s) has no output", i, m.Tool.Title)
		}
		if strings.HasPrefix(m.Tool.Output, "Created At:") {
			t.Fatalf("card %d kept the host's banner: %q", i, m.Tool.Output)
		}
	}
	if !strings.Contains(tools[0].Tool.Output, "antigravity guide") {
		t.Fatalf("view_file output not attached to its own card: %q", tools[0].Tool.Output)
	}
	if !strings.Contains(tools[1].Tool.Output, "hooks.md") {
		t.Fatalf("list_dir output not attached to its own card: %q", tools[1].Tool.Output)
	}
	if !strings.Contains(tools[2].Tool.Output, "notes body") {
		t.Fatalf("generic output not attached to its own card: %q", tools[2].Tool.Output)
	}
	if tools[0].Tool.Output == tools[2].Tool.Output {
		t.Fatal("a later result was stolen by an earlier card (the matchSlot fallback bug)")
	}
	for i := 1; i < len(tl.Messages); i++ {
		if tl.Messages[i].Seq != tl.Messages[i-1].Seq+1 {
			t.Fatalf("seq %d after %d", tl.Messages[i].Seq, tl.Messages[i-1].Seq)
		}
	}
}

// TestTranscriptStaleBaselineOnFileRewrite is blocker M2's reader half: when
// the host truncates and rewrites a session file, the delta says so.
func TestTranscriptStaleBaselineOnFileRewrite(t *testing.T) {
	gen := t.TempDir()
	var body strings.Builder
	body.WriteString(recordLine(t, userRecord("第一问")))
	for i := 0; i < 99; i++ {
		body.WriteString(recordLine(t, plannerRecord(1+2*i, "", "答")))
	}
	path := writeLogBody(t, gen, fakeCID, body.String())

	r := newTestReader(t, gen, fakeCID)
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	if tl.TotalSeq != 100 {
		t.Fatalf("baseline total = %d, want 100", tl.TotalSeq)
	}
	// Nothing new: an ordinary empty delta, on the same baseline.
	quiet, err := r.syncDelta(tl.Rev, tl.ResetCount)
	if err != nil {
		t.Fatal(err)
	}
	if quiet.Changed || quiet.Reset {
		t.Fatalf("unchanged read = %+v", quiet)
	}

	// The host rewrites the file with three rows in it.
	rewritten := recordLine(t, userRecord("只剩一问了")) +
		recordLine(t, plannerRecord(1, "", "答一")) +
		recordLine(t, plannerRecord(3, "", "答二"))
	if err := os.WriteFile(path, []byte(rewritten), 0o644); err != nil {
		t.Fatal(err)
	}

	delta, err := r.syncDelta(tl.Rev, tl.ResetCount)
	if err != nil {
		t.Fatal(err)
	}
	if !delta.Reset {
		t.Fatalf("rewrite not reported as a stale baseline: %+v", delta)
	}
	if delta.TotalSeq != 3 {
		t.Fatalf("total after rewrite = %d, want 3", delta.TotalSeq)
	}
	if len(delta.Messages) != 3 {
		t.Fatalf("stale delta carried %d messages, want the whole 3-message timeline", len(delta.Messages))
	}
	if delta.Messages[0].Text != "只剩一问了" {
		t.Fatalf("stale delta is not the new timeline: %+v", delta.Messages[0])
	}
}

// TestRefreshReportsStaleBaselineOnRewrite is the same thing through the
// manager, which is where the frame bit is decided.
func TestRefreshReportsStaleBaselineOnRewrite(t *testing.T) {
	gen := t.TempDir()
	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir(), IdleTimeout: time.Minute})
	defer m.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	var body strings.Builder
	body.WriteString(recordLine(t, userRecord("第一问")))
	for i := 0; i < 99; i++ {
		body.WriteString(recordLine(t, plannerRecord(1+2*i, "", "答")))
	}
	path := writeLogBody(t, gen, fakeCID, body.String())

	added, total, _, changed, stale, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatal(err)
	}
	if !changed || stale || len(added) != 100 || total != 100 {
		t.Fatalf("first sync = changed:%v stale:%v n:%d total:%d", changed, stale, len(added), total)
	}

	if err := os.WriteFile(path, []byte(recordLine(t, userRecord("重写后"))+
		recordLine(t, plannerRecord(1, "", "答一"))+
		recordLine(t, plannerRecord(3, "", "答二"))), 0o644); err != nil {
		t.Fatal(err)
	}
	added, total, _, changed, stale, err = m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatal(err)
	}
	if !changed || !stale {
		t.Fatalf("rewrite = changed:%v stale:%v", changed, stale)
	}
	if total != 3 || len(added) != 3 {
		t.Fatalf("rewrite sync = total:%d n:%d, want 3/3", total, len(added))
	}
}

// TestTranscriptStaleBaselineOnRebuiltReader covers S2: an LRU eviction (or a
// new bridge process) builds a reader with no memory of what it already sent.
// Its first delta is the whole timeline, and it must say so instead of looking
// like an ordinary increment of rows the phone already holds.
func TestTranscriptStaleBaselineOnRebuiltReader(t *testing.T) {
	gen := t.TempDir()
	path := writeLogBody(t, gen, fakeCID, recordLine(t, userRecord("一问"))+recordLine(t, plannerRecord(1, "", "一答")))

	st := NewTranscriptStore()
	first := st.get(protocol.SourceDesktop, fakeCID,
		filepath.Join(gen, "antigravity", "brain", fakeCID, ".system_generated", "logs"),
		filepath.Join(gen, "antigravity", "brain", fakeCID))
	tl, err := first.timeline()
	if err != nil {
		t.Fatal(err)
	}
	appendBody(t, path, recordLine(t, userRecord("二问")))

	// A file-backed revision cursor, then a brand-new reader for the same
	// session: the phone's cursor survives, the reader's memory does not.
	rebuilt := NewTranscriptStore().get(protocol.SourceDesktop, fakeCID,
		filepath.Join(gen, "antigravity", "brain", fakeCID, ".system_generated", "logs"),
		filepath.Join(gen, "antigravity", "brain", fakeCID))
	delta, err := rebuilt.syncDelta(tl.Rev, tl.ResetCount)
	if err != nil {
		t.Fatal(err)
	}
	if !delta.Reset {
		t.Fatalf("a rebuilt reader served the whole timeline as an increment: %+v", delta)
	}
	if delta.TotalSeq != 3 || len(delta.Messages) != 3 {
		t.Fatalf("rebuilt baseline = total:%d n:%d, want the whole 3-message timeline", delta.TotalSeq, len(delta.Messages))
	}
	// ... and the bit is consumed: the next read is an ordinary empty delta.
	next, err := rebuilt.syncDelta(delta.Rev, delta.Resets)
	if err != nil {
		t.Fatal(err)
	}
	if next.Changed || next.Reset {
		t.Fatalf("second read of a rebuilt reader = %+v", next)
	}
}

// TestTranscriptDeltaDetachedFromInPlaceUpdates covers S1: a delta handed to
// the WS layer must not alias the reader's live ToolCall, or the frame being
// serialized changes under it when the next append settles the card.
func TestTranscriptDeltaDetachedFromInPlaceUpdates(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, userRecord("跑一下")) +
		recordLine(t, plannerRecord(1, "", "", toolCall("run_command", map[string]any{"CommandLine": "sleep 5"})))
	path := writeLogBody(t, gen, fakeCID, body)

	r := newTestReader(t, gen, fakeCID)
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	delta, err := r.syncDelta(0, tl.ResetCount)
	if err != nil {
		t.Fatal(err)
	}
	var handed *protocol.ToolCall
	for _, m := range delta.Messages {
		if m.Tool != nil {
			handed = m.Tool
		}
	}
	if handed == nil || handed.Status != "running" {
		t.Fatalf("expected a running card in the delta: %+v", delta.Messages)
	}

	appendBody(t, path, recordLine(t, genericRecord(2, "DONE", "Created At: a\nCompleted At: b\nall done")))
	update, err := r.syncDelta(delta.Rev, delta.Resets)
	if err != nil {
		t.Fatal(err)
	}
	if len(update.Messages) != 1 || update.Messages[0].Tool.Status != "completed" {
		t.Fatalf("in-place update = %+v", update.Messages)
	}
	if handed.Status != "running" || handed.Output != "" {
		t.Fatalf("the frame already handed out was mutated in place: %+v", handed)
	}
}

// TestTranscriptPendingTrimKeepsOpenSlot covers S5: the awaiting-result queue
// is capped by how many slots are still OPEN, not by its length, so a card
// whose result never came cannot be pushed out by later finished ones.
func TestTranscriptPendingTrimKeepsOpenSlot(t *testing.T) {
	gen := t.TempDir()
	var body strings.Builder
	body.WriteString(recordLine(t, userRecord("开始")))
	// One card that never gets its result row (the host died mid-step).
	body.WriteString(recordLine(t, plannerRecord(1, "", "", toolCall("run_command", map[string]any{"CommandLine": "long-running"}))))
	body.WriteString(recordLine(t, genericRecord(2, "RUNNING", "started")))
	// Then more finished cards than the queue limit.
	for i := 0; i < transcriptPendingLimit+8; i++ {
		step := 3 + 2*i
		body.WriteString(recordLine(t, plannerRecord(step, "", "", toolCall("read_file", map[string]any{"Path": "C:\\f.md"}))))
		body.WriteString(recordLine(t, genericRecord(step+1, "DONE", "ok")))
	}
	// Its result finally lands, long after the queue would have dropped it.
	body.WriteString(recordLine(t, genericRecord(2, "DONE", "Created At: a\nCompleted At: b\nfinished late")))
	writeLogBody(t, gen, fakeCID, body.String())

	r := newTestReader(t, gen, fakeCID)
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	tools := toolMessages(tl.Messages)
	if len(tools) != transcriptPendingLimit+9 {
		t.Fatalf("cards = %d, want %d", len(tools), transcriptPendingLimit+9)
	}
	if tools[0].Tool.Status != "completed" {
		t.Fatalf("the open slot was trimmed away: %+v", tools[0].Tool)
	}
	if !strings.Contains(tools[0].Tool.Output, "finished late") {
		t.Fatalf("late result did not reach its card: %q", tools[0].Tool.Output)
	}
	if len(r.pending) > transcriptPendingLimit {
		t.Fatalf("pending queue grew to %d, cap is %d", len(r.pending), transcriptPendingLimit)
	}
	open := 0
	for _, s := range r.pending {
		if !s.done {
			open++
		}
	}
	if open != 0 {
		t.Fatalf("%d slots still open after every result was written", open)
	}
}

// TestReconcileAfterTurnWaitsForTheLateFlush covers S3: the host had not
// written the turn's rows when the turn ended. The turn must stay in the
// snapshot, and when its rows land they must be absorbed — not pushed as a
// second copy under reader numbering.
func TestReconcileAfterTurnWaitsForTheLateFlush(t *testing.T) {
	gen := t.TempDir()
	path := writeLogBody(t, gen, fakeCID, recordLine(t, userRecord("旧问"))+recordLine(t, plannerRecord(1, "", "旧答")))

	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir(), IdleTimeout: time.Minute})
	defer m.Close()
	s := m.session(protocol.SourceDesktop, fakeCID)

	r := m.readerFor(protocol.SourceDesktop, fakeCID)
	tl, err := r.timeline()
	if err != nil {
		t.Fatal(err)
	}
	// The snapshot as endTurn left it: the two rows the reader knows plus the
	// turn the phone already streamed live.
	s.histMu.Lock()
	s.hist = append(cloneMessages(tl.Messages),
		protocol.Message{ID: "x-3-user", Role: protocol.RoleUser, Text: "新问", Seq: 3},
		protocol.Message{ID: "x-4-assistant", Role: protocol.RoleAssistant, Text: "新答", Seq: 4})
	s.histSeq = len(s.hist)
	s.histMu.Unlock()

	// The file still has only the two old rows: the turn is NOT on disk.
	m.reconcileAfterTurn(s, 4, 2, false)
	s.histMu.Lock()
	kept := len(s.hist)
	s.histMu.Unlock()
	if kept != 4 {
		t.Fatalf("snapshot shrank to %d messages: the turn was swallowed", kept)
	}
	if s.turnFlushSnapshot() == nil {
		t.Fatal("no pending-flush expectation installed for a turn the host has not written")
	}

	// The host finally writes the turn.
	appendBody(t, path, recordLine(t, userRecord("新问"))+recordLine(t, plannerRecord(3, "", "新答")))
	added, total, _, changed, stale, err := m.syncTranscript(s)
	if err != nil {
		t.Fatal(err)
	}
	if stale {
		t.Fatalf("absorbing a turn must not look like a stale baseline")
	}
	if changed || len(added) != 0 {
		t.Fatalf("the turn was pushed a second time: changed:%v added:%+v", changed, added)
	}
	if total != 4 {
		t.Fatalf("total = %d, want 4", total)
	}
	if s.turnFlushSnapshot() != nil {
		t.Fatal("the pending expectation was not cleared")
	}
	s.histMu.Lock()
	defer s.histMu.Unlock()
	if len(s.hist) != 4 || s.hist[3].Text != "新答" {
		t.Fatalf("snapshot did not adopt the reader's timeline: %+v", s.hist)
	}
}

// TestLiveAndHistoryNumberingAgree covers S4 on a real ACP turn: the turn
// streams through the builder while its rows land in a transcript, and the
// two numbering paths must agree about Seq, ID and content — otherwise the
// phone shows the same reply twice, or one message's text under another's
// position.
func TestLiveAndHistoryNumberingAgree(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	dir := filepath.Join(gen, "antigravity", "brain", fakeCID, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, transcriptFullFile)
	prior := recordLine(t, userRecord("旧问")) + recordLine(t, plannerRecord(1, "", "旧答"))
	if err := os.WriteFile(path, []byte(prior), 0o644); err != nil {
		t.Fatal(err)
	}
	m := externalTestManager(t, rec, gen, "ACP_FAKE_TRANSCRIPT="+path)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}

	done := make(chan error, 1)
	go func() {
		_, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "你好", nil)
		done <- err
	}()
	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("prompt: %v", err)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("prompt did not finish")
	}

	// The last live frame that carries a whole message is the tool card.
	var last *protocol.Message
	for _, f := range rec.snapshot() {
		if f.Message != nil && f.Message.Role == protocol.RoleTool {
			msg := f.Message
			last = msg
		}
	}
	if last == nil || last.Seq == 0 {
		for _, f := range rec.snapshot() {
			if f.Message != nil {
				t.Logf("frame %s role=%s seq=%d id=%s", f.Type, f.Message.Role, f.Message.Seq, f.Message.ID)
			} else {
				t.Logf("frame %s", f.Type)
			}
		}
		t.Fatalf("no live tool frame carried a Seq")
	}

	hist, err := m.HistoryQuery(ctx, protocol.SourceDesktop, fakeCID, HistoryQuery{})
	if err != nil {
		t.Fatalf("history: %v", err)
	}
	var same *protocol.Message
	for i := range hist.Messages {
		if hist.Messages[i].Seq == last.Seq {
			same = &hist.Messages[i]
		}
	}
	if same == nil {
		t.Fatalf("history has no message at seq %d (total %d)", last.Seq, hist.TotalSeq)
	}
	if same.ID != last.ID || same.Role != last.Role {
		t.Fatalf("live %d/%s vs history %d/%s", last.Seq, last.ID, same.Seq, same.ID)
	}
	if same.Tool == nil || same.Tool.Status != "completed" {
		t.Fatalf("history card at seq %d = %+v", same.Seq, same.Tool)
	}
	if hist.TotalSeq < last.Seq {
		t.Fatalf("history total %d is behind the live last seq %d", hist.TotalSeq, last.Seq)
	}
	if tail := hist.Messages[len(hist.Messages)-1]; tail.Role != protocol.RoleAssistant ||
		!strings.Contains(tail.Text, "完成") {
		t.Fatalf("history tail = %+v", tail)
	}
}
