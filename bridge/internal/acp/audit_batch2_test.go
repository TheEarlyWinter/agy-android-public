package acp

import (
	"context"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// A08: a turn cancelled while still preparing (registered, but the
// prompt never issued) must abort before session/prompt — the agent
// must never start generating — and the NEXT turn proceeds normally.
func TestCancelDuringPreparingNeverIssuesPrompt(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	writeTranscript(t, gen, fakeCID, "seed\n")
	if _, err := m.History(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("initial history: %v", err)
	}

	turnID := m.RegisterPreparing(protocol.SourceDesktop, fakeCID)
	if err := m.Cancel(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("cancel: %v", err)
	}
	stop, err := m.PromptTurn(ctx, protocol.SourceDesktop, fakeCID, "不该执行", nil, turnID, "")
	if err != nil {
		t.Fatalf("PromptTurn after cancel: %v", err)
	}
	if stop != "cancelled" {
		t.Fatalf("stop = %q, want cancelled", stop)
	}
	// The fake agent asks for approval when a real prompt reaches it;
	// any permission frame here would prove the prompt was issued.
	for _, f := range rec.snapshot() {
		if f.Type == protocol.ServerPermissionRequest {
			t.Fatalf("cancelled preparing turn issued a prompt: %+v", f)
		}
	}
	td := rec.waitFor(t, protocol.ServerTurnDone, 5*time.Second)
	if td.StopReason != "cancelled" {
		t.Fatalf("turn_done stopReason = %q, want cancelled", td.StopReason)
	}

	// The following turn is unaffected by the earlier cancel.
	done, perm := startTurn(t, m, rec, "你好")
	finishTurn(t, m, rec, perm, done)
}

// A07: Cancel is a terminal exit for pending cards — the phone must be
// told (permission_resolved) exactly once, and the card must leave the
// pending set. A resolved frame is an ending, never an approval.
func TestCancelEmitsResolvedForPendingCard(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	m := externalTestManager(t, rec, gen)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	writeTranscript(t, gen, fakeCID, "seed\n")
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	done, perm := startTurn(t, m, rec, "需要审批")
	permID := perm.Permission.ID
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 1 {
		t.Fatalf("pending before cancel = %d, want 1", len(perms))
	}

	if err := m.Cancel(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("cancel: %v", err)
	}
	resolved := rec.waitFor(t, protocol.ServerPermissionResolved, 10*time.Second)
	if resolved.Permission == nil || resolved.Permission.ID != permID {
		t.Fatalf("resolved frame = %+v, want id %s", resolved.Permission, permID)
	}
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 0 {
		t.Fatalf("pending after cancel = %d, want 0", len(perms))
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("turn after cancel: %v", err)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("turn did not finish after cancel")
	}
	// Exactly one resolved emit for this id across the whole recording.
	count := 0
	for _, f := range rec.snapshot() {
		if f.Type == protocol.ServerPermissionResolved && f.Permission != nil && f.Permission.ID == permID {
			count++
		}
	}
	if count != 1 {
		t.Fatalf("permission_resolved emitted %d times, want exactly 1", count)
	}
}
