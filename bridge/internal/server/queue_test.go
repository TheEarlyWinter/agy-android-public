package server

// Phase 10, step 10.5.2 (plan 2A): queueing a phone prompt while the desktop app
// still owns the session, and dispatching it by itself once the desktop settles.
// The stub engine stands in for `agy acp`, so the whole chain is exercised
// without a real agent: no process, no transcript, deterministic verdicts.

import (
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

// fastQueue shrinks the queue cadences so a test settles in milliseconds.
func fastQueue(s *testServer) {
	s.srv.queuePoll = 5 * time.Millisecond
	s.srv.queueSettle = 10 * time.Millisecond
	s.srv.queueTimeout = 3 * time.Second
}

// waitFor blocks until cond holds or the budget runs out.
func waitFor(t *testing.T, budget time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(budget)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(2 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func stubPrompts(e *stubEngine) []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return append([]string(nil), e.prompts...)
}

func stubCalls(e *stubEngine) []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return append([]string(nil), e.calls...)
}

func setBusy(e *stubEngine, polls int, reason string) {
	e.mu.Lock()
	e.busyLeft = polls
	e.busyReason = reason
	e.mu.Unlock()
}

func queueKeyOf(t *testServer) string { return queueKey(protocol.SourceDesktop, srvCID) }

// TestBusyPromptIsQueuedAndNeverIssued is the core of 2A: while the desktop is
// working, the bridge must not open a second turn. The message is parked, the
// phone is told why, and `session/prompt` is never called.
func TestBusyPromptIsQueuedAndNeverIssued(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	s.srv.queueTimeout = 2 * time.Second
	setBusy(s.engine, 1000, acp.BusyReasonRunningStep)
	// The desktop already appended something: it must reach the phone first.
	s.engine.mu.Lock()
	s.engine.refreshChanged = true
	s.engine.refreshAdded = []protocol.Message{{ID: "mx", Role: protocol.RoleAssistant, Text: "电脑端新回复", Seq: 2}}
	s.engine.refreshTotal = 2
	s.engine.mu.Unlock()

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "你好", Images: []string{"att_keep"}, ClientMessageID: "cm-1",
	})

	frames := drainFrames(c, 200*time.Millisecond)
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != 1 {
		t.Fatalf("expected exactly one desktop_busy_queued, got %v", frameTypeNames(frames))
	}
	q := queued[0]
	if q.Text != "你好" || q.ClientMessageID != "cm-1" {
		t.Fatalf("held draft not echoed: %+v", q)
	}
	if q.QueueID == "" {
		t.Fatal("busy_queued frame has no queueId")
	}
	if q.Reason != acp.BusyReasonRunningStep {
		t.Fatalf("reason = %q, want %q", q.Reason, acp.BusyReasonRunningStep)
	}
	if len(q.Images) != 1 || q.Images[0] != "att_keep" {
		t.Fatalf("attachment ids not echoed: %+v", q.Images)
	}
	if q.Source != protocol.SourceDesktop || q.CID != srvCID {
		t.Fatalf("frame identity lost: %+v", q)
	}

	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("session/prompt was issued while the desktop was busy: %v", got)
	}
	if ack := framesOfType(frames, protocol.ServerPromptAck); len(ack) != 0 {
		t.Fatalf("prompt_ack must wait for the real send: %v", frameTypeNames(frames))
	}
	if sync := framesOfType(frames, protocol.ServerHistorySync); len(sync) != 1 {
		t.Fatalf("queued prompt did not sync the desktop increment first: %v", frameTypeNames(frames))
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 1 {
		t.Fatalf("queue holds %d messages, want 1", n)
	}

	// Withdraw it so the watcher exits and the test leaves nothing running.
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: q.QueueID,
	})
	waitFor(t, time.Second, "queue to empty", func() bool { return s.srv.queueLen(queueKeyOf(s)) == 0 })
}

// TestQueueDispatchesAfterDesktopSettles walks the whole 2A chain: busy -> two
// idle polls with a settled window -> close+load (refresh) -> the prompt really
// goes out -> the phone is told the queue cleared.
func TestQueueDispatchesAfterDesktopSettles(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	// Busy for the prompt itself plus two poll ticks, then idle.
	setBusy(s.engine, 3, acp.BusyReasonPendingTool)
	s.engine.mu.Lock()
	s.engine.refreshChanged = true
	s.engine.refreshAdded = []protocol.Message{{ID: "mx", Role: protocol.RoleAssistant, Text: "电脑端新回复", Seq: 2}}
	s.engine.refreshTotal = 2
	s.engine.mu.Unlock()

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "帮我跑一下测试", ClientMessageID: "cm-2",
	})
	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("prompt issued while busy: %v", got)
	}

	waitFor(t, 2*time.Second, "the queued prompt to be dispatched", func() bool {
		return len(stubPrompts(s.engine)) == 1
	})
	if got := stubPrompts(s.engine); got[0] != "帮我跑一下测试|0" {
		t.Fatalf("dispatched prompt = %v", got)
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 0 {
		t.Fatalf("queue not drained: %d", n)
	}

	// Ordering: the reload (session/close + load -> history_sync) happens
	// before our own turn appends to the same transcript. The first refresh is
	// the enqueue-time sync; the second one is the pre-dispatch reload.
	calls := stubCalls(s.engine)
	if len(calls) != 3 || calls[0] != "refresh" || calls[1] != "refresh" || calls[2] != "prompt:帮我跑一下测试" {
		t.Fatalf("call order = %v, want refresh, refresh, prompt", calls)
	}

	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	// Review round 3: two dispatched verdicts — claim (turn begins) and
	// finish (turn went out) — so a phone that reconnected mid-dispatch
	// also learns the outcome. Both carry the queue identity, versions
	// strictly increase.
	if len(cleared) != 2 {
		t.Fatalf("expected claim+finish desktop_queue_cleared frames, got %v", frameTypeNames(frames))
	}
	for _, cf := range cleared {
		if cf.Reason != QueueReasonDispatched {
			t.Fatalf("cleared reason = %q, want dispatched", cf.Reason)
		}
		if cf.QueueID == "" || cf.ClientMessageID != "cm-2" {
			t.Fatalf("cleared frame lost the queue identity: %+v", cf)
		}
	}
	if cleared[1].QueueVersion <= cleared[0].QueueVersion {
		t.Fatalf("claim/finish versions must increase: %+v", cleared)
	}
	ack := framesOfType(frames, protocol.ServerPromptAck)
	if len(ack) != 1 || ack[0].ClientMessageID != "cm-2" {
		t.Fatalf("dispatched turn did not get a prompt_ack: %v", frameTypeNames(frames))
	}
	// The reload frame must land before the cleared frame, so the phone paints
	// the desktop's reply and then returns to the normal stream.
	lastSync, clearedAt := -1, -1
	for i, f := range frames {
		if f.Type == protocol.ServerHistorySync {
			lastSync = i
		}
		if f.Type == protocol.ServerDesktopQueueCleared && clearedAt < 0 {
			clearedAt = i
		}
	}
	if lastSync < 0 || clearedAt < 0 || lastSync > clearedAt {
		t.Fatalf("history_sync must precede the cleared frame: %v", frameTypeNames(frames))
	}
}

// TestQueuedMessagesDispatchInFifoOrder keeps several parked messages in order:
// both go out, oldest first, on one turn at a time.
func TestQueuedMessagesDispatchInFifoOrder(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 3, acp.BusyReasonRecentWrite)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	for _, text := range []string{"第一条", "第二条"} {
		s.srv.dispatch(c, protocol.ClientFrame{
			Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: text,
		})
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 2 {
		t.Fatalf("queue holds %d messages, want 2", n)
	}
	waitFor(t, 2*time.Second, "both messages to be dispatched", func() bool {
		return len(stubPrompts(s.engine)) == 2
	})
	got := stubPrompts(s.engine)
	if got[0] != "第一条|0" || got[1] != "第二条|0" {
		t.Fatalf("dispatch order = %v", got)
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 0 {
		t.Fatalf("queue not drained: %d", n)
	}
}

// TestQueuedMessageCanBeCanceled is cancel_queued: the message is withdrawn
// before it is ever sent and the phone learns why.
func TestQueuedMessageCanBeCanceled(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 1000, acp.BusyReasonRunningStep)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: "算了别发了",
	})
	frames := drainFrames(c, 200*time.Millisecond)
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != 1 {
		t.Fatalf("no queued frame: %v", frameTypeNames(frames))
	}

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: queued[0].QueueID,
	})
	frames = drainFrames(c, 200*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 {
		t.Fatalf("cancel did not broadcast a cleared frame: %v", frameTypeNames(frames))
	}
	if cleared[0].Reason != QueueReasonCanceled || cleared[0].QueueID != queued[0].QueueID {
		t.Fatalf("canceled frame = %+v", cleared[0])
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 0 {
		t.Fatalf("canceled message still queued: %d", n)
	}
	// Even after the desktop goes idle nothing may be sent.
	setBusy(s.engine, 0, "")
	time.Sleep(120 * time.Millisecond)
	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("a canceled message was dispatched anyway: %v", got)
	}

	// An unknown queue id is a no-op, not a crash.
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: "q_nope",
	})
}

// TestRecentExternalWriteQueuesInsteadOfExternalBusy pins the gate order fixed
// in review: the phase-8 guard fires on a 3s write window while DesktopBusy
// already calls a 15s write busy, so with the guard first the phone got the old
// external_busy "send anyway?" card for every collision inside 3s and could
// never reach the automatic queue. With the busy gate first, one frame that
// trips both — the transcript moved inside 3s and the desktop is still busy —
// must be parked: desktop_busy_queued, zero external_busy, zero session/prompt.
func TestRecentExternalWriteQueuesInsteadOfExternalBusy(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	// Both verdicts true at once: the guard's 3s window and the 2A gate.
	s.engine.mu.Lock()
	s.engine.externalActive = true
	s.engine.refreshChanged = true
	s.engine.refreshAdded = []protocol.Message{{ID: "mx", Role: protocol.RoleAssistant, Text: "电脑端新回复", Seq: 2}}
	s.engine.refreshTotal = 2
	s.engine.mu.Unlock()
	setBusy(s.engine, 1000, acp.BusyReasonRecentWrite)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "电脑端刚写过", ClientMessageID: "cm-rw",
	})

	frames := drainFrames(c, 300*time.Millisecond)
	if busy := framesOfType(frames, protocol.ServerExternalBusy); len(busy) != 0 {
		t.Fatalf("old external_busy card came back instead of the queue: %v", frameTypeNames(frames))
	}
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != 1 {
		t.Fatalf("expected exactly one desktop_busy_queued, got %v", frameTypeNames(frames))
	}
	if queued[0].Reason != acp.BusyReasonRecentWrite || queued[0].ClientMessageID != "cm-rw" {
		t.Fatalf("queued frame = %+v", queued[0])
	}
	if queued[0].QueueID == "" {
		t.Fatal("queued frame has no queueId")
	}
	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("session/prompt was issued on a colliding recent write: %v", got)
	}
	key := queueKey(protocol.SourceDesktop, srvCID)
	if n := s.srv.queueLen(key); n != 1 {
		t.Fatalf("queue holds %d messages, want 1", n)
	}

	// Withdraw it so the watcher exits and the test leaves nothing running.
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: queued[0].QueueID,
	})
	waitFor(t, time.Second, "queue to empty", func() bool { return s.srv.queueLen(key) == 0 })
	if got := framesOfType(drainFrames(c, 100*time.Millisecond), protocol.ServerExternalBusy); len(got) != 0 {
		t.Fatalf("a late external_busy still reached the phone: %v", got)
	}
}

// TestForcedPromptSkipsTheQueue is the "still send anyway" path: force=true goes
// straight through, even while the desktop is busy.
func TestForcedPromptSkipsTheQueue(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 1000, acp.BusyReasonRunningStep)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "就要现在发", Force: true,
	})
	waitFor(t, time.Second, "the forced prompt to be issued", func() bool {
		return len(stubPrompts(s.engine)) == 1
	})
	frames := drainFrames(c, 200*time.Millisecond)
	if queued := framesOfType(frames, protocol.ServerDesktopBusyQueued); len(queued) != 0 {
		t.Fatalf("force was queued instead of sent: %v", frameTypeNames(frames))
	}
	if n := s.srv.queueLen(queueKeyOf(s)); n != 0 {
		t.Fatalf("force left something queued: %d", n)
	}
}

// TestQueueTimesOutAndCleansUp: the desktop never settles. The phone gets a
// failure it can act on and the queue is emptied instead of pinning the message
// forever.
func TestQueueTimesOutAndCleansUp(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	s.srv.queueTimeout = 120 * time.Millisecond
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "排队等到超时", ClientMessageID: "cm-t",
	})
	waitFor(t, 2*time.Second, "the queue to time out", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 0
	})
	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].Reason != QueueReasonTimeout {
		t.Fatalf("timeout did not broadcast a cleared frame: %v", frameTypeNames(frames))
	}
	errs := framesOfType(frames, protocol.ServerError)
	if len(errs) != 1 {
		t.Fatalf("timeout must tell the phone the send failed: %v", frameTypeNames(frames))
	}
	if errs[0].ClientMessageID != "cm-t" || errs[0].Error == "" {
		t.Fatalf("failure frame = %+v", errs[0])
	}
	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("a timed-out message was dispatched: %v", got)
	}
}

// TestQueueWatcherIsPerSession checks the bookkeeping that keeps a chatty phone
// from stacking pollers: one watcher per session, however many messages.
func TestQueueWatcherIsPerSession(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 3, acp.BusyReasonRecentWrite)

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)

	for i := 0; i < 3; i++ {
		s.srv.dispatch(c, protocol.ClientFrame{
			Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: "同一条会话",
		})
	}
	s.srv.qmu.Lock()
	watchers := len(s.srv.qwatch)
	s.srv.qmu.Unlock()
	if watchers != 1 {
		t.Fatalf("%d watchers for one session, want 1", watchers)
	}
	waitFor(t, 2*time.Second, "all three messages to be dispatched", func() bool {
		return len(stubPrompts(s.engine)) == 3
	})
	waitFor(t, time.Second, "the watcher to retire", func() bool {
		s.srv.qmu.Lock()
		defer s.srv.qmu.Unlock()
		return len(s.srv.qwatch) == 0
	})
}
