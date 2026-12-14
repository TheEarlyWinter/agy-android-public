package acp

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

func newTestManagerMode(t *testing.T, rec *recorder, env ...string) *Manager {
	t.Helper()
	m := NewManager(Options{
		Exe:         os.Args[0],
		GenDir:      t.TempDir(),
		StateDir:    t.TempDir(),
		IdleTimeout: time.Minute,
		Env:         append([]string{"ACP_FAKE_HELPER=1"}, env...),
	})
	m.SetSink(rec.emit)
	t.Cleanup(m.Close)
	return m
}

func userTexts(msgs []protocol.Message) []string {
	var out []string
	for _, m := range msgs {
		if m.Role == protocol.RoleUser {
			out = append(out, m.Text)
		}
	}
	return out
}

// A steer that arrives mid-turn must not wait for the turn's wire lock: it
// queues at once, and the Prompt loop runs it exactly once after the turn
// it interrupted finishes.
func TestSteerQueuesWhileTurnRunsAndExecutesOnceAfter(t *testing.T) {
	rec := newRecorder()
	m := newTestManagerMode(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}

	done := make(chan struct {
		stop string
		err  error
	}, 1)
	go func() {
		stop, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "first", nil)
		done <- struct {
			stop string
			err  error
		}{stop, err}
	}()

	perm1 := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if perm1.Permission == nil {
		t.Fatalf("permission frame without payload: %+v", perm1)
	}

	// The turn is still blocked on the permission answer; Steer has to
	// come back now, not after the turn ends.
	steered := make(chan error, 1)
	go func() { steered <- m.Steer(ctx, protocol.SourceDesktop, fakeCID, "second") }()
	select {
	case err := <-steered:
		if err != nil {
			t.Fatalf("Steer: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Steer blocked behind the running turn")
	}
	select {
	case <-done:
		t.Fatal("the first turn finished before its permission was answered")
	default:
	}

	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm1.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission 1: %v", err)
	}
	perm2 := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if perm2.Permission == nil || perm2.Permission.ID == perm1.Permission.ID {
		t.Fatalf("second turn's permission: %+v", perm2.Permission)
	}
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm2.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission 2: %v", err)
	}

	select {
	case res := <-done:
		if res.err != nil {
			t.Fatalf("Prompt: %v", res.err)
		}
		if res.stop != "end_turn" {
			t.Fatalf("stop = %q", res.stop)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("prompt with queued steer did not finish")
	}

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	seconds := 0
	for _, u := range userTexts(hist.Messages) {
		if u == "second" {
			seconds++
		}
	}
	if seconds != 1 {
		t.Fatalf("steered text ran %d times, want exactly 1 (users: %q)", seconds, userTexts(hist.Messages))
	}
}

// Cancel must reach the agent while its turn is still running: it clears
// the steer queue and notifies the agent's process without taking the wire
// lock and without starting a process.
func TestCancelDeliveredWhileTurnRuns(t *testing.T) {
	rec := newRecorder()
	marker := filepath.Join(t.TempDir(), "cancel.txt")
	m := newTestManagerMode(t, rec, "ACP_FAKE_MODE=holdprompt", "ACP_FAKE_CANCEL_OUT="+marker)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}

	done := make(chan struct {
		stop string
		err  error
	}, 1)
	go func() {
		stop, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "first", nil)
		done <- struct {
			stop string
			err  error
		}{stop, err}
	}()
	rec.waitFor(t, protocol.ServerTextDelta, 15*time.Second)

	if err := m.Steer(ctx, protocol.SourceDesktop, fakeCID, "should-not-run"); err != nil {
		t.Fatalf("Steer: %v", err)
	}

	cancelled := make(chan error, 1)
	go func() { cancelled <- m.Cancel(ctx, protocol.SourceDesktop, fakeCID) }()
	select {
	case err := <-cancelled:
		if err != nil {
			t.Fatalf("Cancel: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Cancel blocked behind the running turn")
	}

	select {
	case res := <-done:
		if res.err != nil {
			t.Fatalf("Prompt: %v", res.err)
		}
		if res.stop != "cancelled" {
			t.Fatalf("stop = %q, want cancelled", res.stop)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("cancelled prompt did not return")
	}

	// The prompt may return via context cancellation before the agent
	// processes the notify: wait for the agent's own signal explicitly
	// instead of reading the marker file at an arbitrary instant.
	waitForFile(t, marker, "cancel", 5*time.Second)

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	for _, u := range userTexts(hist.Messages) {
		if u == "should-not-run" {
			t.Fatalf("steer queued before cancel still ran: %q", userTexts(hist.Messages))
		}
	}
}

// A finished turn stamps the session's last-assistant time, which the list
// summary carries for the phone's unread marker.
func TestListCarriesLastAssistantAt(t *testing.T) {
	rec := newRecorder()
	m := newTestManagerMode(t, rec, "ACP_FAKE_MODE=holdprompt")
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "first", nil)
		done <- err
	}()
	rec.waitFor(t, protocol.ServerTextDelta, 15*time.Second)
	if err := m.Cancel(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("Cancel: %v", err)
	}
	if err := <-done; err != nil {
		t.Fatalf("Prompt: %v", err)
	}
	rows, err := m.List(ctx, protocol.SourceDesktop)
	if err != nil {
		t.Fatalf("List: %v", err)
	}
	found := false
	for _, r := range rows {
		if r.CID == fakeCID {
			found = true
			if r.LastAssistantAt <= 0 {
				t.Fatalf("LastAssistantAt = %d, want the finished reply's time", r.LastAssistantAt)
			}
		}
	}
	if !found {
		t.Fatalf("session missing from list: %+v", rows)
	}
}

// A mid-turn history read must not renumber the streaming message: the
// snapshot carries the partial message under its live id, and later deltas
// keep extending that same id in the final transcript.
func TestSnapshotDoesNotRenumberStreamingMessage(t *testing.T) {
	var frames []protocol.ServerFrame
	b := NewBuilder(protocol.SourceDesktop, fakeCID, true, func(f protocol.ServerFrame) {
		frames = append(frames, f)
	})
	b.TextDelta("你好，")
	snap := b.SnapshotMessages()
	if len(snap) != 1 {
		t.Fatalf("snapshot = %+v", snap)
	}
	liveID := snap[0].ID
	b.TextDelta("世界")
	final := b.Messages()
	if len(final) != 1 || final[0].ID != liveID || final[0].Text != "你好，世界" {
		t.Fatalf("final = %+v, want one message %s with both halves", final, liveID)
	}
}

// A live diff frame carries a truncated preview; the stored message keeps
// the full texts for history.
func TestDiffLiveFrameIsPreviewStoredIsFull(t *testing.T) {
	var frames []protocol.ServerFrame
	b := NewBuilder(protocol.SourceDesktop, fakeCID, true, func(f protocol.ServerFrame) {
		frames = append(frames, f)
	})
	big := strings.Repeat("x", diffPreviewBytes*3)
	b.Diff(&protocol.Diff{Path: "a.txt", OldText: big, NewText: big})
	if len(frames) != 1 || frames[0].Message == nil || frames[0].Message.Diff == nil {
		t.Fatalf("frames = %+v", frames)
	}
	live := frames[0].Message.Diff
	if !live.Truncated || len(live.OldText) >= len(big) {
		t.Fatalf("live diff not truncated: truncated=%v old len %d", live.Truncated, len(live.OldText))
	}
	stored := b.Messages()
	if len(stored) != 1 || stored[0].Diff == nil || stored[0].Diff.OldText != big || stored[0].Diff.Truncated {
		t.Fatalf("stored diff = %+v", stored)
	}
}
