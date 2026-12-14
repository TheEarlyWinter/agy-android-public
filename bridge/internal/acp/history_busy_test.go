package acp

// A history request must not wait for a running turn. The ACP agent answers
// session/load in milliseconds even mid-turn; the wait used to come from the
// bridge holding the session's wire lock across session/prompt. These tests pin
// that down: the read path answers from the live snapshot, and the snapshot is
// still complete and ordered once the turn is over.

import (
	"context"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// startTurn launches one prompt and waits until the agent asks for approval,
// which is the point where the turn is unambiguously in flight.
func startTurn(t *testing.T, m *Manager, rec *recorder, text string) (chan error, protocol.ServerFrame) {
	t.Helper()
	done := make(chan error, 1)
	go func() {
		_, err := m.Prompt(context.Background(), protocol.SourceDesktop, fakeCID, text, nil)
		done <- err
	}()
	return done, rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
}

func finishTurn(t *testing.T, m *Manager, rec *recorder, perm protocol.ServerFrame, done chan error) {
	t.Helper()
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Prompt: %v", err)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("turn did not finish")
	}
}

// messageText flattens one message for assertions.
func messageText(m protocol.Message) string {
	var b strings.Builder
	b.WriteString(m.Text)
	b.WriteString(m.Thought)
	if m.Tool != nil {
		b.WriteString(m.Tool.Title)
		b.WriteString(m.Tool.Command)
	}
	if m.Diff != nil {
		b.WriteString(m.Diff.Path)
	}
	return b.String()
}

func indexOfMessage(msgs []protocol.Message, needle string) int {
	for i, m := range msgs {
		if strings.Contains(messageText(m), needle) {
			return i
		}
	}
	return -1
}

func assertUniqueIDs(t *testing.T, msgs []protocol.Message) {
	t.Helper()
	seen := map[string]bool{}
	for _, m := range msgs {
		if m.ID == "" {
			t.Fatalf("message without an id: %+v", m)
		}
		if seen[m.ID] {
			t.Fatalf("duplicate message id %q: the phone dedupes by id and would drop one", m.ID)
		}
		seen[m.ID] = true
	}
}

func TestHistoryDuringTurnReturnsSnapshotFast(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}

	done, perm := startTurn(t, m, rec, "你好")

	// The regression: this call used to sit on the session lock until the turn
	// ended (60s in the phone's budget). It must answer from the snapshot.
	hctx, hcancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer hcancel()
	start := time.Now()
	hist, err := m.History(hctx, protocol.SourceDesktop, fakeCID)
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("history during a turn failed after %s: %v", elapsed, err)
	}
	if elapsed > 2*time.Second {
		t.Fatalf("history took %s during a turn, want < 2s", elapsed)
	}
	t.Logf("history during turn: %d messages in %s", len(hist.Messages), elapsed)

	// The snapshot must carry the prompt and the words streamed so far, plus
	// the tool card the turn is waiting on.
	if indexOfMessage(hist.Messages, "你好") < 0 {
		t.Fatalf("snapshot lost the prompt: %+v", hist.Messages)
	}
	if indexOfMessage(hist.Messages, "我来跑个命令") < 0 {
		t.Fatalf("snapshot lost the streamed text: %+v", hist.Messages)
	}
	if indexOfMessage(hist.Messages, "dir") < 0 {
		t.Fatalf("snapshot lost the running tool call: %+v", hist.Messages)
	}
	assertUniqueIDs(t, hist.Messages)

	finishTurn(t, m, rec, perm, done)

	// After the turn the replay must hold the whole thing, in order.
	after, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("history after the turn: %v", err)
	}
	t.Logf("history after turn: %d messages", len(after.Messages))
	iUser := indexOfMessage(after.Messages, "你好")
	iText := indexOfMessage(after.Messages, "我来跑个命令")
	iTool := indexOfMessage(after.Messages, "dir")
	iEnd := indexOfMessage(after.Messages, "完成。")
	if iUser < 0 || iText < 0 || iTool < 0 || iEnd < 0 {
		t.Fatalf("history after the turn lost content: %+v", after.Messages)
	}
	if !(iUser < iText && iText < iTool && iTool < iEnd) {
		t.Fatalf("history out of order: user=%d text=%d tool=%d end=%d", iUser, iText, iTool, iEnd)
	}
	assertUniqueIDs(t, after.Messages)
}

func TestHistoryDuringSecondTurnKeepsFirstTurn(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}

	done1, perm1 := startTurn(t, m, rec, "第一回合")
	finishTurn(t, m, rec, perm1, done1)

	done2, perm2 := startTurn(t, m, rec, "第二回合")
	hctx, hcancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer hcancel()
	start := time.Now()
	hist, err := m.History(hctx, protocol.SourceDesktop, fakeCID)
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("history during turn two: %v", err)
	}
	if elapsed > 2*time.Second {
		t.Fatalf("history took %s during turn two, want < 2s", elapsed)
	}
	iFirst := indexOfMessage(hist.Messages, "完成。")
	iSecond := indexOfMessage(hist.Messages, "第二回合")
	if iFirst < 0 {
		t.Fatalf("snapshot lost the finished first turn: %+v", hist.Messages)
	}
	if iSecond < 0 {
		t.Fatalf("snapshot lost the running second turn: %+v", hist.Messages)
	}
	if iFirst > iSecond {
		t.Fatalf("turns out of order: first=%d second=%d", iFirst, iSecond)
	}
	assertUniqueIDs(t, hist.Messages)

	finishTurn(t, m, rec, perm2, done2)
}

func TestHistoryMidTurnDoesNotStealTheStream(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	done, perm := startTurn(t, m, rec, "你好")

	hctx, hcancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer hcancel()
	if _, err := m.History(hctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("history during turn: %v", err)
	}
	// The read must not have replaced the turn's session/update hook: the rest
	// of the turn still has to reach the phone.
	finishTurn(t, m, rec, perm, done)

	var sawFinalText, sawTurnDone bool
	for _, f := range rec.snapshot() {
		switch f.Type {
		case protocol.ServerTextDelta:
			if f.Delta == "完成。" {
				sawFinalText = true
			}
		case protocol.ServerTurnDone:
			sawTurnDone = true
		}
	}
	if !sawFinalText {
		t.Fatalf("the tail of the turn never streamed; frames: %v", frameTypes(rec.snapshot()))
	}
	if !sawTurnDone {
		t.Fatalf("turn_done missing; frames: %v", frameTypes(rec.snapshot()))
	}
}

func TestHistoryDoesNotWaitForAReplay(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	m.opts.Env = append(m.opts.Env, "ACP_FAKE_MODE=slowload")
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	firstDone := make(chan error, 1)
	go func() {
		_, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
		firstDone <- err
	}()
	time.Sleep(50 * time.Millisecond) // let the first replay take the session

	start := time.Now()
	hctx, hcancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer hcancel()
	hist, err := m.History(hctx, protocol.SourceDesktop, fakeCID)
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("concurrent history: %v", err)
	}
	if elapsed > time.Second {
		t.Fatalf("concurrent history waited %s behind a replay", elapsed)
	}
	if len(hist.Messages) != 0 {
		t.Fatalf("an empty snapshot is expected before the first replay lands: %+v", hist.Messages)
	}
	if err := <-firstDone; err != nil {
		t.Fatalf("first history: %v", err)
	}
}

func TestSnapshotMessageIDsAreUniqueAcrossTurns(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	for i, prompt := range []string{"第一回合", "第二回合"} {
		done, perm := startTurn(t, m, rec, prompt)
		hctx, hcancel := context.WithTimeout(context.Background(), 2*time.Second)
		hist, err := m.History(hctx, protocol.SourceDesktop, fakeCID)
		hcancel()
		if err != nil {
			t.Fatalf("turn %d history: %v", i+1, err)
		}
		assertUniqueIDs(t, hist.Messages)
		finishTurn(t, m, rec, perm, done)
	}
}
