package acp

// Phase 10, step 10.1: the two read-only aggregates the phone's home inbox is
// built from — every answerable card across sources, and every running turn.
// These run against the manager's real pending map and real audit-A08 turn
// registry, no agent process involved.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

const (
	actDesktopCID = "aaaa0000-1111-2222-3333-444444444444"
	actSecondCID     = "bbbb0000-1111-2222-3333-444444444444"
)

func newActivityManager(t *testing.T) *Manager {
	t.Helper()
	m := NewManager(Options{GenDir: t.TempDir(), StateDir: t.TempDir(), IdleTimeout: time.Minute})
	t.Cleanup(m.Close)
	return m
}

func addPerm(m *Manager, src protocol.Source, cid, id, tool string) {
	m.addPending(&pendingItem{
		ID: id, Kind: "permission", Source: src, CID: cid,
		Perm: protocol.PermissionRequest{
			ID: id, Source: src, SessionID: cid, ToolName: tool, Command: "dir",
			AtMs: time.Now().UnixMilli(),
		},
		Reply: make(chan pendingReply, 1), CreatedAt: time.Now(),
	})
}

func addQuestion(m *Manager, src protocol.Source, cid, id, text string) {
	m.addPending(&pendingItem{
		ID: id, Kind: "question", Source: src, CID: cid,
		Q: protocol.Question{
			ID: id, Source: src, SessionID: cid, Question: text,
			AtMs: time.Now().UnixMilli(),
		},
		Reply: make(chan pendingReply, 1), CreatedAt: time.Now(),
	})
}

// TestAllPendingAggregatesSessions is the "two sessions both have work" case
// the inbox is built for: one flat list, each entry carrying its own source,
// session and (when known) title.
func TestAllPendingAggregatesSessions(t *testing.T) {
	m := newActivityManager(t)
	m.session(protocol.SourceDesktop, actDesktopCID).setTitle("装修主对话")
	m.session(protocol.SourceDesktop, actSecondCID).setTitle("跑测试")

	addPerm(m, protocol.SourceDesktop, actDesktopCID, "p-desktop", "run_command")
	addQuestion(m, protocol.SourceDesktop, actSecondCID, "q-second", "用哪个分支？")
	// A session the bridge never opened has no title: empty, not invented.
	addPerm(m, protocol.SourceDesktop, "cccc0000-1111-2222-3333-444444444444", "p-untitled", "edit_file")

	perms, questions := m.AllPending()
	if len(perms) != 2 {
		t.Fatalf("permissions = %d, want 2 (%+v)", len(perms), perms)
	}
	if len(questions) != 1 {
		t.Fatalf("questions = %d, want 1 (%+v)", len(questions), questions)
	}

	var desktop, untitled *protocol.PendingPermissionItem
	for i := range perms {
		switch perms[i].Request.ID {
		case "p-desktop":
			desktop = &perms[i]
		case "p-untitled":
			untitled = &perms[i]
		}
	}
	if desktop == nil || untitled == nil {
		t.Fatalf("both sessions must be present: %+v", perms)
	}
	if desktop.Source != protocol.SourceDesktop || desktop.CID != actDesktopCID {
		t.Fatalf("desktop item identity lost: %+v", desktop)
	}
	if desktop.SessionTitle != "装修主对话" {
		t.Fatalf("desktop title = %q", desktop.SessionTitle)
	}
	if desktop.Request.ToolName != "run_command" || desktop.Request.Command != "dir" {
		t.Fatalf("request body lost: %+v", desktop.Request)
	}
	if untitled.Source != protocol.SourceDesktop || untitled.SessionTitle != "" {
		t.Fatalf("unknown title must stay empty: %+v", untitled)
	}

	q := questions[0]
	if q.Source != protocol.SourceDesktop || q.CID != actSecondCID || q.SessionTitle != "跑测试" {
		t.Fatalf("question item = %+v", q)
	}
	if q.Question.Question != "用哪个分支？" {
		t.Fatalf("question body lost: %+v", q.Question)
	}

	// Empty aggregates are empty slices, never nil: they go straight onto the
	// wire for a phone that renders "nothing to do" from an array.
	empty := newActivityManager(t)
	p2, q2 := empty.AllPending()
	if p2 == nil || q2 == nil {
		t.Fatal("empty AllPending returned nil slices")
	}
	if len(p2) != 0 || len(q2) != 0 {
		t.Fatalf("empty manager invented cards: %+v %+v", p2, q2)
	}
}

// TestAllPendingFiltersOrphans pins the A07 rule on the inbox: a card restored
// from state/pending.json after a restart has no live ACP request behind it, so
// it can never be answered and must not sit in the inbox (nor in the count the
// phone badges).
func TestAllPendingFiltersOrphans(t *testing.T) {
	state := t.TempDir()
	// A persisted card from "before the restart".
	records := []pendingRecord{{
		ID: "p-orphan", Kind: "permission", Source: protocol.SourceDesktop, CID: actDesktopCID,
		Perm:      protocol.PermissionRequest{ID: "p-orphan", Source: protocol.SourceDesktop, SessionID: actDesktopCID, ToolName: "run_command"},
		CreatedAt: time.Now().UnixMilli(),
	}, {
		ID: "q-orphan", Kind: "question", Source: protocol.SourceDesktop, CID: actSecondCID,
		Q:         protocol.Question{ID: "q-orphan", Source: protocol.SourceDesktop, SessionID: actSecondCID, Question: "旧提问"},
		CreatedAt: time.Now().UnixMilli(),
	}}
	b, err := json.Marshal(records)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(state, "pending.json"), b, 0o600); err != nil {
		t.Fatal(err)
	}

	m := NewManager(Options{GenDir: t.TempDir(), StateDir: state, IdleTimeout: time.Minute})
	t.Cleanup(m.Close)

	// loadPending restored both as orphans: nothing live to answer.
	perms, questions := m.AllPending()
	if len(perms) != 0 || len(questions) != 0 {
		t.Fatalf("orphans leaked into the inbox: %+v %+v", perms, questions)
	}

	// A live card on top of the same store is still reported.
	addPerm(m, protocol.SourceDesktop, actDesktopCID, "p-live", "run_command")
	perms, questions = m.AllPending()
	if len(perms) != 1 || perms[0].Request.ID != "p-live" {
		t.Fatalf("live card missing next to orphans: %+v", perms)
	}
	if len(questions) != 0 {
		t.Fatalf("orphan question leaked: %+v", questions)
	}
}

// TestRunningSessionsListsLiveTurns covers the "running" list: only sessions
// with a non-cancelled registration, with their title and start time.
func TestRunningSessionsListsLiveTurns(t *testing.T) {
	m := newActivityManager(t)

	if got := m.RunningSessions(); got == nil || len(got) != 0 {
		t.Fatalf("idle manager must return an empty non-nil list, got %#v", got)
	}

	m.session(protocol.SourceDesktop, actDesktopCID).setTitle("装修主对话")
	m.session(protocol.SourceDesktop, actSecondCID).setTitle("跑测试")
	desktopTurn := m.RegisterPreparing(protocol.SourceDesktop, actDesktopCID)
	secondTurn := m.RegisterPreparing(protocol.SourceDesktop, actSecondCID)
	// A session with no turn at all must not be listed.
	m.session(protocol.SourceDesktop, "dddd0000-1111-2222-3333-444444444444")

	got := m.RunningSessions()
	if len(got) != 2 {
		t.Fatalf("running = %d, want 2 (%+v)", len(got), got)
	}
	byCID := map[string]protocol.RunningSessionItem{}
	for _, item := range got {
		byCID[item.CID] = item
	}
	if byCID[actDesktopCID].Title != "装修主对话" || byCID[actDesktopCID].Source != protocol.SourceDesktop {
		t.Fatalf("desktop running item = %+v", byCID[actDesktopCID])
	}
	if byCID[actSecondCID].Title != "跑测试" {
		t.Fatalf("second running item = %+v", byCID[actSecondCID])
	}
	for _, item := range got {
		if item.StartedMs <= 0 {
			t.Fatalf("startedMs not stamped: %+v", item)
		}
		if item.StartedMs > time.Now().UnixMilli()+1000 {
			t.Fatalf("startedMs in the future: %+v", item)
		}
	}

	// Finishing a turn retires exactly that row.
	m.AbandonPreparing(protocol.SourceDesktop, actDesktopCID, desktopTurn)
	got = m.RunningSessions()
	if len(got) != 1 || got[0].CID != actSecondCID {
		t.Fatalf("abandoned turn still listed: %+v", got)
	}

	// A cancelled turn counts as idle even before it is reaped (it matches what
	// the session's own busy flag reports).
	m.session(protocol.SourceDesktop, actSecondCID).cancelTurns()
	if got := m.RunningSessions(); len(got) != 0 {
		t.Fatalf("cancelled turn still listed: %+v", got)
	}
	m.AbandonPreparing(protocol.SourceDesktop, actSecondCID, secondTurn)

	// Titles are per-session state, so a session that never got one reports "".
	turn := m.RegisterPreparing(protocol.SourceDesktop, "eeee0000-1111-2222-3333-444444444444")
	got = m.RunningSessions()
	if len(got) != 1 || got[0].Title != "" {
		t.Fatalf("untitled running item = %+v", got)
	}
	m.AbandonPreparing(protocol.SourceDesktop, "eeee0000-1111-2222-3333-444444444444", turn)
}

// TestActivityAggregatesSerializeAsArrays wires the manager output through the
// protocol type: an empty bridge still encodes [] for all three lists.
func TestActivityAggregatesSerializeAsArrays(t *testing.T) {
	m := newActivityManager(t)
	perms, questions := m.AllPending()
	resp := protocol.ActivityResponse{
		Permissions: perms, Questions: questions, Running: m.RunningSessions(),
		ServerNowMs: time.Now().UnixMilli(),
	}
	b, err := json.Marshal(resp)
	if err != nil {
		t.Fatal(err)
	}
	var back map[string]json.RawMessage
	if err := json.Unmarshal(b, &back); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"permissions", "questions", "running"} {
		if string(back[key]) != "[]" {
			t.Fatalf("%s = %s, want []", key, string(back[key]))
		}
	}
}
