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

// waitForFile polls until [path] exists and contains [substr] — a
// condition wait on the fake agent's own signal, never a fixed sleep
// followed by a hopeful read (audit A08 round 2).
func waitForFile(t *testing.T, path, substr string, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if b, err := os.ReadFile(path); err == nil && strings.Contains(string(b), substr) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	b, err := os.ReadFile(path)
	t.Fatalf("timed out waiting for %q in %s (content %q, err %v)", substr, path, string(b), err)
}

// Order 1 (A08 round 2): cancel CONFIRMED first — the prompt frame must
// never reach the agent. Registration is cancelled synchronously by
// Cancel; PromptTurn must then abort without issuing.
func TestCancelConfirmedBeforePromptWriteNeverReachesAgent(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	marker := filepath.Join(t.TempDir(), "cancel.txt")
	m := externalTestManager(t, rec, gen, "ACP_FAKE_CANCEL_OUT="+marker)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// No transcript on disk on purpose: this test is about the ACP write path,
	// and a session WITH a transcript is served by the v1.3.1 read channel
	// instead, which never attaches a worker here to cancel. History replays
	// through the fake agent and attaches it.
	if _, err := m.History(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("initial history: %v", err)
	}

	turnID := m.RegisterPreparing(protocol.SourceDesktop, fakeCID)
	if err := m.Cancel(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("cancel: %v", err)
	}
	// The agent explicitly received the cancel notification.
	waitForFile(t, marker, "cancel", 5*time.Second)

	stop, err := m.PromptTurn(ctx, protocol.SourceDesktop, fakeCID, "绝不能执行", nil, turnID, "")
	if err != nil {
		t.Fatalf("PromptTurn: %v", err)
	}
	if stop != "cancelled" {
		t.Fatalf("stop = %q, want cancelled", stop)
	}
	// The fake emits thought/text chunks only after RECEIVING a prompt;
	// any such frame (or the seeded user line in history) proves a leak.
	for _, f := range rec.snapshot() {
		if f.Type == protocol.ServerTextDelta || f.Type == protocol.ServerPermissionRequest {
			t.Fatalf("suppressed prompt reached the agent: %+v", f)
		}
	}
	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("history: %v", err)
	}
	for _, u := range userTexts(hist.Messages) {
		if u == "绝不能执行" {
			t.Fatalf("suppressed prompt seeded history: %q", userTexts(hist.Messages))
		}
	}

	// The next turn still runs normally.
	done, perm := startTurn(t, m, rec, "你好")
	finishTurn(t, m, rec, perm, done)
}

// Order 2 (A08 round 2): prompt WRITTEN first (agent proof: its text
// delta came back), then cancel — the cancel must land AFTER the
// prompt, end that turn as cancelled, and not revive queued steers.
func TestPromptWrittenBeforeCancelThenCancelLandsAfter(t *testing.T) {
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

	// Proof the prompt frame was written and received: the fake emits
	// its first chunk only after handling session/prompt.
	rec.waitFor(t, protocol.ServerTextDelta, 15*time.Second)

	if err := m.Steer(ctx, protocol.SourceDesktop, fakeCID, "should-not-run"); err != nil {
		t.Fatalf("Steer: %v", err)
	}
	if err := m.Cancel(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("Cancel: %v", err)
	}
	// The agent explicitly received session/cancel.
	waitForFile(t, marker, "cancel", 5*time.Second)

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

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	foundFirst, foundSteer := false, false
	for _, u := range userTexts(hist.Messages) {
		if u == "first" {
			foundFirst = true
		}
		if u == "should-not-run" {
			foundSteer = true
		}
	}
	if !foundFirst {
		t.Fatalf("written prompt missing from history: %q", userTexts(hist.Messages))
	}
	if foundSteer {
		t.Fatalf("steer queued behind a cancelled turn revived: %q", userTexts(hist.Messages))
	}
}
