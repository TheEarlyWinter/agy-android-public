package server

// Review fix 2: cancel_queued is confirmed, atomic against dispatch,
// and idempotent. The phone only restores its draft (or sends a force
// replacement) after a "canceled" verdict; "already_started" means the
// dispatcher claimed the item and it must never be resent.

import (
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

func parkOne(t *testing.T, s *testServer, c *wsClient, text, cmid string) protocol.ServerFrame {
	t.Helper()
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: text, Images: []string{"att_1"}, ClientMessageID: cmid,
	})
	frames := drainFrames(c, 200*time.Millisecond)
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != 1 {
		t.Fatalf("expected one desktop_busy_queued, got %v", frameTypeNames(frames))
	}
	if s.srv.queueLen(queueKeyOf(s)) != 1 {
		t.Fatal("test message was not parked")
	}
	// busyLeft is huge, so the watcher can never settle into dispatching
	// while the test manipulates the queue by hand.
	return queued[0]
}

func cancelFrames(t *testing.T, s *testServer, c *wsClient, queueID string) []protocol.ServerFrame {
	t.Helper()
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: queueID,
	})
	return drainFrames(c, 200*time.Millisecond)
}

func TestQueueCancelParkedItemIsConfirmedCanceled(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkOne(t, s, c, "later please", "cm-cancel-1")
	frames := cancelFrames(t, s, c, q.QueueID)

	results := framesOfType(frames, protocol.ServerQueueCancelResult)
	if len(results) != 1 || results[0].Reason != QueueCancelCanceled {
		t.Fatalf("cancel result = %+v", results)
	}
	if results[0].QueueID != q.QueueID || results[0].ClientMessageID != "cm-cancel-1" {
		t.Fatalf("result identity lost: %+v", results[0])
	}
	if results[0].Text != "later please" || len(results[0].Images) != 1 {
		t.Fatalf("result must echo the held draft: %+v", results[0])
	}
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].Reason != QueueReasonCanceled {
		t.Fatalf("canceled broadcast = %+v", cleared)
	}
	if s.srv.queueLen(queueKeyOf(s)) != 0 {
		t.Fatal("queue not empty after confirmed cancel")
	}
	if got := stubPrompts(s.engine); len(got) != 0 {
		t.Fatalf("canceled message was executed anyway: %v", got)
	}

	// Idempotent retry (confirm lost to a disconnect, double-tap): the
	// tombstone repeats the verdict, with no second broadcast and no
	// execution.
	frames = cancelFrames(t, s, c, q.QueueID)
	results = framesOfType(frames, protocol.ServerQueueCancelResult)
	if len(results) != 1 || results[0].Reason != QueueCancelCanceled {
		t.Fatalf("retry cancel result = %+v", results)
	}
	if cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared); len(cleared) != 0 {
		t.Fatalf("retry rebroadcast cleared: %+v", cleared)
	}
}

func TestQueueCancelAfterClaimAnswersAlreadyStarted(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkOne(t, s, c, "race me", "cm-claim-1")
	// The dispatcher wins the race: claim the head item exactly as
	// dispatchQueue does, then the cancel lands.
	item, _, ok := s.srv.queueClaimNext(queueKeyOf(s))
	if !ok || item.QueueID != q.QueueID {
		t.Fatalf("claim failed: %+v ok=%v", item, ok)
	}
	frames := cancelFrames(t, s, c, q.QueueID)
	results := framesOfType(frames, protocol.ServerQueueCancelResult)
	if len(results) != 1 || results[0].Reason != QueueCancelAlreadyStarted {
		t.Fatalf("claimed cancel result = %+v, want already_started", results)
	}
	if cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared); len(cleared) != 0 {
		t.Fatalf("claimed cancel must not broadcast canceled: %+v", cleared)
	}
	s.srv.queueFinishDispatch(q.QueueID)
}

// Review fix 3: subscribe replays the held queue — parked items as
// desktop_busy_queued (older clients rebuild cards from that alone) and
// the authoritative queue_snapshot with version + dispatching state.
func TestQueueSnapshotReplayedOnSubscribe(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkOne(t, s, c, "first held", "cm-snap-1")
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "second held", ClientMessageID: "cm-snap-2",
	})
	drainFrames(c, 150*time.Millisecond)
	if s.srv.queueLen(queueKeyOf(s)) != 2 {
		t.Fatalf("queue holds %d, want 2", s.srv.queueLen(queueKeyOf(s)))
	}

	// A brand-new connection (restarted phone) subscribes.
	fresh := newFakeClient(s.srv)
	defer fresh.close()
	s.srv.subscribe(fresh, protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	frames := drainFrames(fresh, 200*time.Millisecond)

	replayed := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(replayed) != 2 {
		t.Fatalf("expected 2 busy_queued replays, got %d (%v)", len(replayed), frameTypeNames(frames))
	}
	snaps := framesOfType(frames, protocol.ServerQueueSnapshot)
	if len(snaps) != 1 {
		t.Fatalf("expected one queue_snapshot, got %d", len(snaps))
	}
	snap := snaps[0]
	if snap.QueueVersion != 2 {
		t.Fatalf("snapshot version = %d, want 2 (one per enqueue)", snap.QueueVersion)
	}
	if len(snap.Queued) != 2 || snap.Queued[0].QueueID != q1.QueueID || snap.Queued[0].Text != "first held" {
		t.Fatalf("snapshot items wrong: %+v", snap.Queued)
	}
	if snap.Queued[0].State != "queued" || snap.Queued[1].State != "queued" {
		t.Fatalf("snapshot states wrong: %+v", snap.Queued)
	}

	// Claim the head: a new subscribe must report it dispatching (the
	// restarted phone shows 发送中, never a cancellable card).
	claimed, claimVersion, ok := s.srv.queueClaimNext(queueKeyOf(s))
	if !ok || claimed.QueueID != q1.QueueID || claimVersion != 3 {
		t.Fatalf("claim = %+v v%d ok=%v", claimed, claimVersion, ok)
	}
	defer s.srv.queueFinishDispatch(q1.QueueID)
	fresh2 := newFakeClient(s.srv)
	defer fresh2.close()
	s.srv.subscribe(fresh2, protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	frames = drainFrames(fresh2, 200*time.Millisecond)
	snaps = framesOfType(frames, protocol.ServerQueueSnapshot)
	if len(snaps) != 1 || len(snaps[0].Queued) != 2 {
		t.Fatalf("second snapshot = %+v", snaps)
	}
	states := map[string]string{}
	for _, item := range snaps[0].Queued {
		states[item.QueueID] = item.State
	}
	if states[q1.QueueID] != "dispatching" {
		t.Fatalf("claimed item state = %q, want dispatching (%v)", states[q1.QueueID], states)
	}
	if snaps[0].QueueVersion != 3 {
		t.Fatalf("second snapshot version = %d, want 3", snaps[0].QueueVersion)
	}
	// Only the still-parked item is replayed as busy_queued now.
	if replayed := framesOfType(frames, protocol.ServerDesktopBusyQueued); len(replayed) != 1 {
		t.Fatalf("dispatching item must not replay as cancellable, got %d", len(replayed))
	}
}

// Review fix 3 follow-up: every queue frame carries the bridge
// incarnation epoch, stable within one process.
func TestQueueFramesCarryEpoch(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkOne(t, s, c, "epoch check", "cm-epoch-1")
	if q.QueueEpoch == "" {
		t.Fatal("busy_queued frame carries no queueEpoch")
	}
	frames := cancelFrames(t, s, c, q.QueueID)
	for _, f := range frames {
		if f.Type == protocol.ServerQueueCancelResult || f.Type == protocol.ServerDesktopQueueCleared {
			if f.QueueEpoch != q.QueueEpoch {
				t.Fatalf("%s epoch = %q, want %q", f.Type, f.QueueEpoch, q.QueueEpoch)
			}
		}
	}
	fresh := newFakeClient(s.srv)
	defer fresh.close()
	s.srv.subscribe(fresh, protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	frames = drainFrames(fresh, 200*time.Millisecond)
	snaps := framesOfType(frames, protocol.ServerQueueSnapshot)
	if len(snaps) != 1 || snaps[0].QueueEpoch != q.QueueEpoch {
		t.Fatalf("snapshot epoch = %+v, want %q", snaps, q.QueueEpoch)
	}
}

// Concurrent enqueues must reach a watching client in version order:
// mutation and emission are atomic under qmu, so the channel order is
// the version order by construction.
func TestQueueEnqueueOrderMatchesVersions(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)
	watcher := newFakeClient(s.srv)
	s.srv.hub.add(watcher)
	defer s.srv.hub.remove(watcher)
	defer watcher.close()
	key := string(protocol.SourceDesktop) + "|" + srvCID
	watcher.subs[key] = true

	const n = 8
	done := make(chan struct{}, n)
	for i := 0; i < n; i++ {
		go func(i int) {
			c := newFakeClient(s.srv)
			defer c.close()
			s.srv.dispatch(c, protocol.ClientFrame{
				Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
				Text: "race", ClientMessageID: "cm-race",
			})
			done <- struct{}{}
		}(i)
	}
	for i := 0; i < n; i++ {
		<-done
	}
	frames := drainFrames(watcher, 400*time.Millisecond)
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != n {
		t.Fatalf("watcher saw %d busy_queued frames, want %d", len(queued), n)
	}
	for i, f := range queued {
		if f.QueueVersion != int64(i+1) {
			t.Fatalf("frame %d arrived with version %d (order broken): %+v", i, f.QueueVersion, queued)
		}
		if f.QueueEpoch == "" {
			t.Fatalf("frame %d missing epoch", i)
		}
	}
	s.srv.queueTake(queueKeyOf(s))
}

// A claimed item whose turn fails must still retire loudly: a phone
// that reconnected mid-dispatch gets cleared(dispatch_failed) with the
// held words, triggers a draft restore instead of spinning forever.
func TestQueueFinishFailedNotifiesWithWords(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkOne(t, s, c, "will fail", "cm-fail-1")
	_, claimVersion, ok := s.srv.queueClaimNext(queueKeyOf(s))
	if !ok {
		t.Fatal("claim failed")
	}
	s.srv.queueFinishDispatchFailed(q.QueueID)
	frames := drainFrames(c, 250*time.Millisecond)
	var failed *protocol.ServerFrame
	for i := range frames {
		if frames[i].Type == protocol.ServerDesktopQueueCleared && frames[i].Reason == QueueReasonDispatchFailed {
			failed = &frames[i]
		}
	}
	if failed == nil {
		t.Fatalf("no dispatch_failed notification: %v", frameTypeNames(frames))
	}
	if failed.QueueID != q.QueueID || failed.Text != "will fail" || len(failed.Images) != 1 {
		t.Fatalf("failure frame lost the held words: %+v", *failed)
	}
	if failed.QueueVersion <= claimVersion || failed.QueueEpoch == "" {
		t.Fatalf("failure frame version/epoch wrong: %+v (claim v%d)", *failed, claimVersion)
	}
	// Finishing again is a no-op (no second notification).
	s.srv.queueFinishDispatchFailed(q.QueueID)
	frames = drainFrames(c, 120*time.Millisecond)
	if n := len(framesOfType(frames, protocol.ServerDesktopQueueCleared)); n != 0 {
		t.Fatalf("double finish re-notified: %d cleared frames", n)
	}
}

func TestQueueCancelUnknownIDAnswersNotFound(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	frames := cancelFrames(t, s, c, "q_never_existed")
	results := framesOfType(frames, protocol.ServerQueueCancelResult)
	if len(results) != 1 || results[0].Reason != QueueCancelNotFound {
		t.Fatalf("unknown cancel result = %+v, want not_found", results)
	}
	if results[0].QueueVersion != 0 {
		t.Fatalf("not_found on a fresh session must carry version 0, got %d", results[0].QueueVersion)
	}
}

func TestQueueVersionsIncreasePerMutation(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkOne(t, s, c, "versioned", "cm-ver-1")
	if q.QueueVersion != 1 {
		t.Fatalf("enqueue version = %d, want 1", q.QueueVersion)
	}
	frames := cancelFrames(t, s, c, q.QueueID)
	results := framesOfType(frames, protocol.ServerQueueCancelResult)
	if len(results) != 1 || results[0].QueueVersion != 2 {
		t.Fatalf("cancel version = %+v, want version 2", results)
	}
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].QueueVersion != 2 {
		t.Fatalf("cleared version = %+v, want version 2", cleared)
	}
}
