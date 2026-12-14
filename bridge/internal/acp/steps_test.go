package acp

// The desktop checklist (update_steps / plan) has two entry points and one
// wire shape. These tests pin both: the disk reader (which is what a phone gets
// from /history and from the 2s external-change watcher) and the live ACP
// stream (which is what it gets while the turn runs).

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// stepsUpdate builds one update_steps tool call the way the host writes it.
func stepsUpdate(steps any) map[string]any {
	return toolCall(updateStepsTool, map[string]any{"steps": steps})
}

// stepRows is the array form: real shape, lower-case keys, no ordering
// guarantee beyond the list itself.
func stepRows(items ...map[string]any) []any {
	out := make([]any, 0, len(items))
	for _, it := range items {
		out = append(out, it)
	}
	return out
}

func step(title, status string) map[string]any {
	return map[string]any{"title": title, "status": status}
}

// TestTranscriptReaderStepsArrayFormat is the form every real transcript on
// this machine uses: args.steps is a native array.
func TestTranscriptReaderStepsArrayFormat(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, userRecord("做点什么")) +
		recordLine(t, plannerRecord(1, "", "",
			stepsUpdate(stepRows(
				step("确认需求", "done"),
				step("写代码", "in_progress"),
				step("跑门禁", "pending"),
			))))
	writeLogBody(t, gen, fakeCID, body)

	tl, err := newTestReader(t, gen, fakeCID).timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	want := []protocol.TodoStep{
		{Title: "确认需求", Status: protocol.StepDone},
		{Title: "写代码", Status: protocol.StepInProgress},
		{Title: "跑门禁", Status: protocol.StepPending},
	}
	if !sameSteps(tl.Steps, want) {
		t.Fatalf("steps = %+v, want %+v", tl.Steps, want)
	}
}

// TestTranscriptReaderStepsStringFormat covers the doubly encoded form the
// plan describes: args.steps is a JSON *string* holding the array.
func TestTranscriptReaderStepsStringFormat(t *testing.T) {
	gen := t.TempDir()
	inner := `[{"title":"第一步","status":"completed"},{"title":"第二步","status":"running"}]`
	body := recordLine(t, plannerRecord(1, "", "",
		toolCall(updateStepsTool, map[string]any{"steps": inner})))
	writeLogBody(t, gen, fakeCID, body)

	tl, err := newTestReader(t, gen, fakeCID).timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	want := []protocol.TodoStep{
		{Title: "第一步", Status: protocol.StepDone},
		{Title: "第二步", Status: protocol.StepInProgress},
	}
	if !sameSteps(tl.Steps, want) {
		t.Fatalf("steps = %+v, want %+v", tl.Steps, want)
	}
}

// TestTranscriptReaderStepsFullReplacement is the semantics that matters for
// the phone's todo bar: a later update_steps replaces the whole list, so the
// in_progress item becomes done instead of being appended as a second entry.
func TestTranscriptReaderStepsFullReplacement(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, userRecord("做点什么")) +
		recordLine(t, plannerRecord(1, "", "",
			stepsUpdate(stepRows(step("写代码", "in_progress"), step("跑门禁", "pending"))))) +
		recordLine(t, genericRecord(2, "DONE", "ok")) +
		recordLine(t, plannerRecord(3, "", "",
			stepsUpdate(stepRows(step("写代码", "completed"), step("跑门禁", "in_progress")))))
	writeLogBody(t, gen, fakeCID, body)

	tl, err := newTestReader(t, gen, fakeCID).timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	want := []protocol.TodoStep{
		{Title: "写代码", Status: protocol.StepDone},
		{Title: "跑门禁", Status: protocol.StepInProgress},
	}
	if !sameSteps(tl.Steps, want) {
		t.Fatalf("steps after replacement = %+v, want %+v", tl.Steps, want)
	}
	if len(tl.Steps) != 2 {
		t.Fatalf("replacement appended instead of replacing: %+v", tl.Steps)
	}
}

// TestTranscriptReaderStepsIncremental: the 2s external-change watcher gets the
// newest list with the delta, so a phone watching the chat converges without a
// second history fetch.
func TestTranscriptReaderStepsIncremental(t *testing.T) {
	gen := t.TempDir()
	path := writeLogBody(t, gen, fakeCID, recordLine(t, userRecord("做点什么"))+
		recordLine(t, plannerRecord(1, "", "",
			stepsUpdate(stepRows(step("第一步", "in_progress"))))))

	r := newTestReader(t, gen, fakeCID)
	first, err := r.timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	base := first.Rev
	if err := os.Remove(path); err == nil {
		// rewrite from scratch below so the reader sees a fresh baseline
		writeLogBody(t, gen, fakeCID, "")
	}

	appendBody(t, path, recordLine(t, genericRecord(2, "DONE", "ok"))+
		recordLine(t, plannerRecord(3, "", "",
			stepsUpdate(stepRows(
				step("第一步", "done"),
				step("第二步", "in_progress"),
			)))))
	delta, err := r.syncDelta(base, first.ResetCount)
	if err != nil {
		t.Fatalf("syncDelta: %v", err)
	}
	if !delta.Changed {
		t.Fatal("delta reported no change after an appended update_steps")
	}
	want := []protocol.TodoStep{
		{Title: "第一步", Status: protocol.StepDone},
		{Title: "第二步", Status: protocol.StepInProgress},
	}
	if !sameSteps(delta.Steps, want) {
		t.Fatalf("delta steps = %+v, want %+v", delta.Steps, want)
	}
}

// TestTranscriptReaderStepsUnknownStatusPassesThrough: the contract says only
// five values are understood, and anything else is echoed verbatim (the phone
// renders it as pending). The bridge must not invent progress.
func TestTranscriptReaderStepsUnknownStatusPassesThrough(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, plannerRecord(1, "", "",
		stepsUpdate(stepRows(step("怪状态", "BLOCKED_ON_USER")))))
	writeLogBody(t, gen, fakeCID, body)

	tl, err := newTestReader(t, gen, fakeCID).timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	if len(tl.Steps) != 1 || tl.Steps[0].Status != "BLOCKED_ON_USER" {
		t.Fatalf("unknown status not passed through: %+v", tl.Steps)
	}
	if !protocol.StepStatusRendersAsPending(tl.Steps[0].Status) {
		t.Fatal("an unknown status must be flagged as pending-rendered")
	}
}

// TestNormalizeStepStatus pins the alias table.
func TestNormalizeStepStatus(t *testing.T) {
	cases := map[string]string{
		"pending":     protocol.StepPending,
		"todo":        protocol.StepPending,
		"not_started": protocol.StepPending,
		"in_progress": protocol.StepInProgress,
		"in-progress": protocol.StepInProgress,
		"running":     protocol.StepInProgress,
		"completed":   protocol.StepDone,
		"done":        protocol.StepDone,
		"skipped":     protocol.StepSkipped,
		"failed":      protocol.StepFailed,
		"error":       protocol.StepFailed,
		"weird":       "weird",
		"":            "",
	}
	for in, want := range cases {
		if got := normalizeStepStatus(in); got != want {
			t.Errorf("normalizeStepStatus(%q) = %q, want %q", in, got, want)
		}
	}
}

// TestHistoryCarriesSteps: /history is where a phone that just opened the chat
// learns the checklist, and the answer must match the transcript.
func TestHistoryCarriesSteps(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	writeTranscript(t, gen, fakeCID, recordLine(t, userRecord("做点什么"))+
		recordLine(t, plannerRecord(1, "", "",
			stepsUpdate(stepRows(step("确认需求", "done"), step("写代码", "in_progress"))))))

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("history: %v", err)
	}
	want := []protocol.TodoStep{
		{Title: "确认需求", Status: protocol.StepDone},
		{Title: "写代码", Status: protocol.StepInProgress},
	}
	if !sameSteps(hist.Steps, want) {
		t.Fatalf("history steps = %+v, want %+v", hist.Steps, want)
	}

	// And the session's own copy is warm now, which is what a subscribe
	// replay reads. Steps() must never go back to "no list".
	if got := m.Steps(protocol.SourceDesktop, fakeCID); !sameSteps(got, want) {
		t.Fatalf("Steps() = %+v, want %+v", got, want)
	}
}

// TestStepsReadsColdTranscript: a phone can subscribe before any history read.
// The list must still arrive, straight off the transcript.
func TestStepsReadsColdTranscript(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	writeTranscript(t, gen, fakeCID, recordLine(t, plannerRecord(1, "", "",
		stepsUpdate(stepRows(step("冷读也可以", "pending"))))))

	got := m.Steps(protocol.SourceDesktop, fakeCID)
	if len(got) != 1 || got[0].Title != "冷读也可以" {
		t.Fatalf("cold Steps() = %+v", got)
	}
}

// TestPlanSessionUpdateEmitsStepsFrame: the live ACP `plan` notification is the
// second source, and it must reach the hub as steps_update immediately — that
// is what makes the phone's todo bar move while the turn runs.
func TestPlanSessionUpdateEmitsStepsFrame(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	s := m.session(protocol.SourceDesktop, fakeCID)
	b := NewBuilder(protocol.SourceDesktop, fakeCID, false, nil)

	raw := json.RawMessage(`{"sessionId":"` + fakeCID + `","update":{"sessionUpdate":"plan","entries":[` +
		`{"content":"确认需求","priority":"high","status":"completed"},` +
		`{"content":"写代码","priority":"high","status":"in_progress"},` +
		`{"content":"跑门禁","priority":"medium","status":"pending"}]}}`)
	m.consumeUpdate(s, b, raw)

	frame := rec.waitFor(t, protocol.ServerStepsUpdate, time.Second)
	want := []protocol.TodoStep{
		{Title: "确认需求", Status: protocol.StepDone},
		{Title: "写代码", Status: protocol.StepInProgress},
		{Title: "跑门禁", Status: protocol.StepPending},
	}
	if !sameSteps(frame.Steps, want) {
		t.Fatalf("plan frame steps = %+v, want %+v", frame.Steps, want)
	}
	if frame.Source != protocol.SourceDesktop || frame.CID != fakeCID {
		t.Fatalf("frame routing = %s/%s", frame.Source, frame.CID)
	}

	// Identical plan again: no second frame (the phone is not spammed by the
	// agent re-announcing the same list every step).
	before := len(rec.snapshot())
	m.consumeUpdate(s, b, raw)
	if got := len(rec.snapshot()); got != before {
		t.Fatalf("an unchanged plan emitted %d extra frames", got-before)
	}
}

// TestUpdateStepsToolCallEmitsStepsFrame: the desktop app's update_steps tool
// call over ACP, with the doubly encoded args form, must produce the same
// frame as plan.
func TestUpdateStepsToolCallEmitsStepsFrame(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	s := m.session(protocol.SourceDesktop, fakeCID)
	b := NewBuilder(protocol.SourceDesktop, fakeCID, false, nil)

	inner := `[{"title":"第一步","status":"done"},{"title":"第二步","status":"in_progress"}]`
	args, err := json.Marshal(map[string]any{"steps": inner})
	if err != nil {
		t.Fatal(err)
	}
	raw := json.RawMessage(`{"sessionId":"` + fakeCID + `","update":{"sessionUpdate":"tool_call",` +
		`"toolCallId":"tc-1","name":"update_steps","status":"in_progress","args":` + string(args) + `}}`)
	m.consumeUpdate(s, b, raw)

	frame := rec.waitFor(t, protocol.ServerStepsUpdate, time.Second)
	want := []protocol.TodoStep{
		{Title: "第一步", Status: protocol.StepDone},
		{Title: "第二步", Status: protocol.StepInProgress},
	}
	if !sameSteps(frame.Steps, want) {
		t.Fatalf("tool_call frame steps = %+v, want %+v", frame.Steps, want)
	}
	// The tool card itself must still be produced: this change is additive,
	// it must not swallow the existing timeline entry.
	if len(b.Messages()) == 0 {
		t.Fatal("update_steps tool call no longer renders a tool card")
	}
}

// TestStepsUpdateToolWithNoStepsIsIgnored: a tool_call that is only named like
// the checklist (no steps argument) must not clear it.
func TestStepsUpdateToolWithNoStepsIsIgnored(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	s := m.session(protocol.SourceDesktop, fakeCID)
	b := NewBuilder(protocol.SourceDesktop, fakeCID, false, nil)

	m.applySteps(s, []protocol.TodoStep{{Title: "保留", Status: protocol.StepPending}})
	rec.waitFor(t, protocol.ServerStepsUpdate, time.Second)

	raw := json.RawMessage(`{"sessionId":"` + fakeCID + `","update":{"sessionUpdate":"tool_call",` +
		`"toolCallId":"tc-2","name":"update_steps","status":"in_progress","args":{}}}`)
	m.consumeUpdate(s, b, raw)

	if got := m.Steps(protocol.SourceDesktop, fakeCID); len(got) != 1 || got[0].Title != "保留" {
		t.Fatalf("a steps-less update_steps wiped the list: %+v", got)
	}
}

// TestExternalUpdateStepsBlipsWithHistorySyncPath: the watcher path
// (RefreshIfExternalChanged) must move the session's list too, because that is
// what the history_sync frame reads when the desktop app writes the file.
func TestExternalUpdateStepsBlipsWithHistorySyncPath(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	path := writeTranscript(t, gen, fakeCID, recordLine(t, userRecord("开始")))
	if _, err := m.History(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("history: %v", err)
	}
	if _, _, _, _, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("baseline refresh: %v", err)
	}

	appendBody(t, path, recordLine(t, plannerRecord(1, "", "",
		stepsUpdate(stepRows(step("第一步", "in_progress"))))))
	stamp := time.Now().Add(2 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}

	added, _, _, changed, _, err := m.RefreshIfExternalChanged(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("refresh: %v", err)
	}
	if !changed || len(added) == 0 {
		t.Fatalf("external update_steps not delivered: changed=%v added=%d", changed, len(added))
	}
	want := []protocol.TodoStep{{Title: "第一步", Status: protocol.StepInProgress}}
	if got := m.Steps(protocol.SourceDesktop, fakeCID); !sameSteps(got, want) {
		t.Fatalf("session steps after external write = %+v, want %+v", got, want)
	}
}

// TestEmptyPlanDoesNotWipeSteps: an update with no entries is "no
// information", not "cleared" — the contract only ever carries a full
// non-empty list, and a stray empty plan must not blank the phone's bar.
func TestEmptyPlanDoesNotWipeSteps(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	s := m.session(protocol.SourceDesktop, fakeCID)
	b := NewBuilder(protocol.SourceDesktop, fakeCID, false, nil)

	m.applySteps(s, []protocol.TodoStep{{Title: "旧任务", Status: protocol.StepPending}})
	rec.waitFor(t, protocol.ServerStepsUpdate, time.Second)
	before := len(rec.snapshot())

	m.consumeUpdate(s, b, json.RawMessage(`{"sessionId":"`+fakeCID+`","update":{"sessionUpdate":"plan","entries":[]}}`))
	if got := len(rec.snapshot()); got != before {
		t.Fatalf("an empty plan emitted %d frames", got-before)
	}
	if got := m.Steps(protocol.SourceDesktop, fakeCID); len(got) != 1 || got[0].Title != "旧任务" {
		t.Fatalf("empty plan wiped the list: %+v", got)
	}
}

// TestStepsNotAffectedByUnrelatedPlannerRecord: only update_steps carries the
// list; every other tool call must leave it untouched.
func TestStepsNotAffectedByUnrelatedPlannerRecord(t *testing.T) {
	gen := t.TempDir()
	body := recordLine(t, plannerRecord(1, "", "",
		stepsUpdate(stepRows(step("保留我", "pending"))))) +
		recordLine(t, plannerRecord(3, "", "",
			toolCall("read_file", map[string]any{"Path": "a.md"})))
	writeLogBody(t, gen, fakeCID, body)

	tl, err := newTestReader(t, gen, fakeCID).timeline()
	if err != nil {
		t.Fatalf("timeline: %v", err)
	}
	if len(tl.Steps) != 1 || tl.Steps[0].Title != "保留我" {
		t.Fatalf("unrelated tool call disturbed the list: %+v", tl.Steps)
	}
}

// TestStepsResetWhenTranscriptRewritten: a truncation/rewrite resets the
// reader's numbering, and the list with it — otherwise a phone rebuilding that
// session would merge a list from a timeline that no longer exists.
func TestStepsResetWhenTranscriptRewritten(t *testing.T) {
	gen := t.TempDir()
	path := writeLogBody(t, gen, fakeCID, recordLine(t, plannerRecord(1, "", "",
		stepsUpdate(stepRows(step("旧清单", "done"))))))

	r := newTestReader(t, gen, fakeCID)
	if tl, err := r.timeline(); err != nil || len(tl.Steps) != 1 {
		t.Fatalf("initial timeline: %+v err=%v", tl.Steps, err)
	}
	// Rewrite the file shorter: the reader must start over.
	if err := os.WriteFile(path, []byte(recordLine(t, userRecord("重来"))), 0o644); err != nil {
		t.Fatal(err)
	}
	stamp := time.Now().Add(3 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}
	tl, err := r.timeline()
	if err != nil {
		t.Fatalf("timeline after rewrite: %v", err)
	}
	if len(tl.Steps) != 0 {
		t.Fatalf("steps survived a rewrite: %+v", tl.Steps)
	}
}

var _ = filepath.Join

// TestHistoryKeepsLiveStepsWhenTranscriptHasNone is P5: the transcript branch
// used to answer out.Steps = tl.Steps unconditionally, so a session whose file
// has no update_steps row yet would report no checklist even though a live
// `plan` had just been broadcast to the same phone. /history and the
// steps_update frame must never contradict each other.
func TestHistoryKeepsLiveStepsWhenTranscriptHasNone(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	// A real transcript with a message but no checklist.
	writeTranscript(t, gen, fakeCID, recordLine(t, userRecord("先干这个")))

	// The live channel learned one first (a plan update the host has not
	// written to disk yet).
	live := []protocol.TodoStep{
		{Title: "先干这个", Status: protocol.StepInProgress},
		{Title: "再干那个", Status: protocol.StepPending},
	}
	m.applySteps(m.session(protocol.SourceDesktop, fakeCID), live)

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("history: %v", err)
	}
	if !sameSteps(hist.Steps, live) {
		t.Fatalf("history dropped the live checklist: %+v", hist.Steps)
	}
	if got := m.Steps(protocol.SourceDesktop, fakeCID); !sameSteps(got, live) {
		t.Fatalf("session steps changed by the read: %+v", got)
	}
}
