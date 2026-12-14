package server

// Batch 1 (audit A02 + A06): watcher exit hand-off atomicity and
// per-message timeout budgets. The interleavings are forced with
// barriers and an injectable queue clock — never with sleep-and-hope.

import (
	"fmt"
	"sort"
	"sync"
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

// fakeQueueClock is the injectable queue clock: time only moves when the
// test advances it, so expiry interleavings are exact.
type fakeQueueClock struct {
	mu  sync.Mutex
	now time.Time
}

func (f *fakeQueueClock) Now() time.Time {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.now
}

func (f *fakeQueueClock) Advance(d time.Duration) {
	f.mu.Lock()
	f.now = f.now.Add(d)
	f.mu.Unlock()
}

func newFakeClockServer(t *testing.T, timeout time.Duration) (*testServer, *fakeQueueClock) {
	t.Helper()
	s := newTestServer(t)
	fastQueue(s)
	s.srv.queueTimeout = timeout
	clk := &fakeQueueClock{now: time.Unix(1_700_000_000, 0)}
	s.srv.queueNowFn = clk.Now
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)
	return s, clk
}

func parkPrompt(t *testing.T, s *testServer, c *wsClient, text, cmid string, images []string) protocol.ServerFrame {
	t.Helper()
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: text, Images: images, ClientMessageID: cmid,
	})
	frames := drainFrames(c, 250*time.Millisecond)
	queued := framesOfType(frames, protocol.ServerDesktopBusyQueued)
	if len(queued) != 1 {
		t.Fatalf("expected one desktop_busy_queued for %q, got %v", cmid, frameTypeNames(frames))
	}
	return queued[0]
}

func watcherActive(s *testServer, key string) bool {
	s.srv.qmu.Lock()
	defer s.srv.qmu.Unlock()
	return s.srv.qwatch[key]
}

// ---- A06: per-item timeout budgets ----------------------------------------

func TestQueueTimeoutIsPerItem(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkPrompt(t, s, c, "first", "cm-p1", nil)
	clk.Advance(20 * time.Minute)
	q2 := parkPrompt(t, s, c, "second", "cm-p2", nil)
	clk.Advance(11 * time.Minute) // q1 age 31m (overdue), q2 age 11m (fine)

	waitFor(t, 2*time.Second, "first item to expire alone", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 1
	})
	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].QueueID != q1.QueueID || cleared[0].Reason != QueueReasonTimeout {
		t.Fatalf("only q1 may time out here: %+v", cleared)
	}
	if errs := framesOfType(frames, protocol.ServerError); len(errs) != 1 || errs[0].ClientMessageID != "cm-p1" {
		t.Fatalf("error frames = %+v", errs)
	}
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 1 || snap[0].QueueID != q2.QueueID || snap[0].State != "queued" {
		t.Fatalf("survivor = %+v, want q2 queued", snap)
	}

	clk.Advance(20 * time.Minute) // q2 age 31m: its own budget runs out
	waitFor(t, 2*time.Second, "second item to expire on its own clock", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 0
	})
	frames = drainFrames(c, 300*time.Millisecond)
	cleared = framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].QueueID != q2.QueueID || cleared[0].Reason != QueueReasonTimeout {
		t.Fatalf("q2 timeout frame = %+v", cleared)
	}
}

func TestQueueLateArrivalGetsFullTimeout(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	parkPrompt(t, s, c, "early", "cm-l1", nil)
	clk.Advance(29 * time.Minute)
	q2 := parkPrompt(t, s, c, "late", "cm-l2", nil)
	// The old watcher-wide deadline (start + 30m) fires right about now;
	// the late item must shrug it off with its own full budget.
	clk.Advance(2 * time.Minute)
	waitFor(t, 2*time.Second, "early item to expire, late item to survive", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 1
	})
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 1 || snap[0].QueueID != q2.QueueID {
		t.Fatalf("survivor = %+v, want the late item", snap)
	}
	clk.Advance(29 * time.Minute) // late age 31m
	waitFor(t, 2*time.Second, "late item to expire on its own clock", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 0
	})
}

func TestQueueExpiresOnlyOverduePrefix(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkPrompt(t, s, c, "one", "cm-x1", nil)
	clk.Advance(10 * time.Minute)
	q2 := parkPrompt(t, s, c, "two", "cm-x2", nil)
	clk.Advance(15 * time.Minute)
	q3 := parkPrompt(t, s, c, "three", "cm-x3", nil)
	clk.Advance(16 * time.Minute) // ages: 41m, 31m, 16m

	waitFor(t, 2*time.Second, "overdue prefix to expire", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 1
	})
	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	got := map[string]bool{}
	for _, cf := range cleared {
		if cf.Reason != QueueReasonTimeout {
			t.Fatalf("unexpected cleared reason %q", cf.Reason)
		}
		got[cf.QueueID] = true
	}
	if len(got) != 2 || !got[q1.QueueID] || !got[q2.QueueID] {
		t.Fatalf("expired set = %v, want q1+q2", got)
	}
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 1 || snap[0].QueueID != q3.QueueID {
		t.Fatalf("survivor = %+v, want q3", snap)
	}
}

func TestQueueTimeoutKeepsRemainingFIFO(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	parkPrompt(t, s, c, "alpha", "cm-f1", nil)
	clk.Advance(10 * time.Minute)
	parkPrompt(t, s, c, "bravo", "cm-f2", nil)
	clk.Advance(10 * time.Minute)
	parkPrompt(t, s, c, "charlie", "cm-f3", nil)
	clk.Advance(11 * time.Minute) // alpha overdue only

	waitFor(t, 2*time.Second, "alpha to expire", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 2
	})
	setBusy(s.engine, 0, "")
	// Keep the fake clock flowing so the settle window passes whenever
	// the watcher happened to pin idleSince (advancing once races it).
	deadline := time.Now().Add(3 * time.Second)
	for len(stubPrompts(s.engine)) < 2 {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for survivors to dispatch: %v", stubPrompts(s.engine))
		}
		clk.Advance(100 * time.Millisecond)
		time.Sleep(10 * time.Millisecond)
	}
	got := stubPrompts(s.engine)
	if got[0] != "bravo|0" || got[1] != "charlie|0" {
		t.Fatalf("dispatch order after expiry = %v, want [bravo charlie]", got)
	}
}

func TestQueueTimeoutDoesNotExpireInFlight(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkPrompt(t, s, c, "claimed", "cm-if1", nil)
	item, _, ok := s.srv.queueClaimNext(queueKeyOf(s))
	if !ok || item.QueueID != q.QueueID {
		t.Fatalf("claim failed: %+v ok=%v", item, ok)
	}
	clk.Advance(2 * time.Hour)
	// Deterministic expiry pass: the in-flight item must be untouched.
	s.srv.expireOverdue(queueKeyOf(s), protocol.SourceDesktop, srvCID, 30*time.Minute)
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 1 || snap[0].QueueID != q.QueueID || snap[0].State != "dispatching" {
		t.Fatalf("in-flight item disturbed: %+v", snap)
	}
	if frames := drainFrames(c, 200*time.Millisecond); len(framesOfType(frames, protocol.ServerDesktopQueueCleared)) != 0 {
		t.Fatalf("in-flight item got a timeout verdict: %v", frameTypeNames(frames))
	}
	s.srv.queueFinishDispatch(q.QueueID)
	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].Reason != QueueReasonDispatched {
		t.Fatalf("finish verdict = %+v, want dispatched", cleared)
	}
}

func TestQueueTimeoutCancelRaceSingleVerdict(t *testing.T) {
	for iter := 0; iter < 25; iter++ {
		s, clk := newFakeClockServer(t, 30*time.Minute)
		c := newFakeClient(s.srv)
		s.srv.hub.add(c)
		q := parkPrompt(t, s, c, "race", "cm-race", []string{"att_1"})
		clk.Advance(31 * time.Minute)

		var wg sync.WaitGroup
		start := make(chan struct{})
		wg.Add(2)
		go func() {
			defer wg.Done()
			<-start
			s.srv.expireOverdue(queueKeyOf(s), protocol.SourceDesktop, srvCID, 30*time.Minute)
		}()
		go func() {
			defer wg.Done()
			<-start
			s.srv.dispatch(c, protocol.ClientFrame{
				Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: q.QueueID,
			})
		}()
		close(start)
		wg.Wait()

		frames := drainFrames(c, 300*time.Millisecond)
		var clearedTimeout, clearedCanceled int
		for _, cf := range framesOfType(frames, protocol.ServerDesktopQueueCleared) {
			if cf.QueueID != q.QueueID {
				continue
			}
			switch cf.Reason {
			case QueueReasonTimeout:
				clearedTimeout++
			case QueueReasonCanceled:
				clearedCanceled++
			default:
				t.Fatalf("iter %d: unexpected cleared reason %q", iter, cf.Reason)
			}
		}
		if clearedTimeout+clearedCanceled != 1 {
			t.Fatalf("iter %d: want exactly one verdict broadcast (timeout=%d canceled=%d), frames=%v",
				iter, clearedTimeout, clearedCanceled, frameTypeNames(frames))
		}
		results := framesOfType(frames, protocol.ServerQueueCancelResult)
		if len(results) != 1 {
			t.Fatalf("iter %d: cancel result count = %d", iter, len(results))
		}
		want := QueueCancelCanceled
		if clearedTimeout == 1 {
			want = QueueReasonTimeout
		}
		if results[0].Reason != want {
			t.Fatalf("iter %d: cancel result %q disagrees with broadcast verdict %q", iter, results[0].Reason, want)
		}
		s.srv.hub.remove(c)
		c.close()
	}
}

func TestQueueTimeoutRetainsTextAndImages(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q := parkPrompt(t, s, c, "带图超时", "cm-ti1", []string{"att_1", "att_2"})
	clk.Advance(31 * time.Minute)
	waitFor(t, 2*time.Second, "item to time out", func() bool {
		return s.srv.queueLen(queueKeyOf(s)) == 0
	})
	frames := drainFrames(c, 300*time.Millisecond)
	cleared := framesOfType(frames, protocol.ServerDesktopQueueCleared)
	if len(cleared) != 1 || cleared[0].QueueID != q.QueueID {
		t.Fatalf("timeout cleared = %+v", cleared)
	}
	if cleared[0].Text != "带图超时" || len(cleared[0].Images) != 2 ||
		cleared[0].Images[0] != "att_1" || cleared[0].Images[1] != "att_2" {
		t.Fatalf("timeout verdict must carry the held draft for reconnect recovery: %+v", cleared[0])
	}
}

// ---- A02: watcher hand-off atomicity ---------------------------------------
//
// The old watcher checked "queue empty" under one lock hold and deleted
// qwatch under another (defer). An enqueue landing in between saw the
// stale qwatch=true, started no successor, and the queue was stranded.
// These tests pin the safe state transitions directly.

func TestQueueWatcherExitConcurrentEnqueue(t *testing.T) {
	s := newTestServer(t)
	key := queueKeyOf(s)
	for iter := 0; iter < 200; iter++ {
		// Fresh state per iteration: a live watcher owning an empty queue.
		s.srv.qmu.Lock()
		s.srv.ensureQueueMapsLocked()
		delete(s.srv.queues, key)
		s.srv.qwatch[key] = true
		s.srv.qmu.Unlock()

		item := queuedPrompt{QueueID: fmt.Sprintf("q-probe-%d", iter), Key: key, Text: "probe"}
		start := make(chan struct{})
		releasedCh := make(chan bool, 1)
		parkedCh := make(chan bool, 1)
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			<-start
			releasedCh <- s.srv.releaseWatcherIfIdle(key)
		}()
		go func() {
			defer wg.Done()
			<-start
			s.srv.qmu.Lock()
			started, _ := s.srv.queueParkLocked(key, item)
			s.srv.qmu.Unlock()
			parkedCh <- started
		}()
		close(start)
		wg.Wait()
		released, started := <-releasedCh, <-parkedCh

		s.srv.qmu.Lock()
		n, owned := len(s.srv.queues[key]), s.srv.qwatch[key]
		s.srv.qmu.Unlock()
		if n > 0 && !owned {
			t.Fatalf("iter %d: parked item left watcherless (released=%v started=%v)", iter, released, started)
		}
		if released && !started {
			t.Fatalf("iter %d: watcher released without a successor while parking", iter)
		}
	}
}

func TestQueueWatcherCancelLastThenEnqueue(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 100000, acp.BusyReasonRunningStep)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkPrompt(t, s, c, "first life", "cm-w1", nil)
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientCancelQueued, Source: protocol.SourceDesktop, CID: srvCID, QueueID: q1.QueueID,
	})
	// The watcher must actually retire (its release is the hand-off), and
	// only then does the next park become visible to us.
	waitFor(t, 2*time.Second, "watcher to retire after cancel-last", func() bool {
		return !watcherActive(s, queueKeyOf(s))
	})
	parkPrompt(t, s, c, "second life", "cm-w2", nil)
	if !watcherActive(s, queueKeyOf(s)) {
		t.Fatal("enqueue after watcher exit did not start a successor")
	}
	setBusy(s.engine, 0, "")
	waitFor(t, 2*time.Second, "second-life prompt to dispatch", func() bool {
		return len(stubPrompts(s.engine)) == 1
	})
	if got := stubPrompts(s.engine); got[0] != "second life|0" {
		t.Fatalf("prompts = %v", got)
	}
}

func TestQueueWatcherTimeoutThenConcurrentEnqueue(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkPrompt(t, s, c, "doomed", "cm-tc1", nil)
	clk.Advance(31 * time.Minute)

	item2 := queuedPrompt{
		QueueID: "q-probe-tc", ClientMessageID: "cm-tc2", Text: "survivor",
		Key: queueKeyOf(s), enqueuedAt: clk.Now(),
	}
	var wg sync.WaitGroup
	start := make(chan struct{})
	wg.Add(2)
	go func() {
		defer wg.Done()
		<-start
		s.srv.expireOverdue(queueKeyOf(s), protocol.SourceDesktop, srvCID, 30*time.Minute)
	}()
	go func() {
		defer wg.Done()
		<-start
		s.srv.qmu.Lock()
		s.srv.queueParkLocked(queueKeyOf(s), item2)
		s.srv.qmu.Unlock()
	}()
	close(start)
	wg.Wait()

	if n := s.srv.queueLen(queueKeyOf(s)); n != 1 {
		t.Fatalf("queue holds %d, want only the survivor", n)
	}
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 1 || snap[0].QueueID != item2.QueueID {
		t.Fatalf("snapshot = %+v, want survivor only (q1=%s)", snap, q1.QueueID)
	}
	if s.srv.releaseWatcherIfIdle(queueKeyOf(s)) {
		t.Fatal("watcher released ownership while the survivor is still parked")
	}
	clk.Advance(31 * time.Minute)
	s.srv.expireOverdue(queueKeyOf(s), protocol.SourceDesktop, srvCID, 30*time.Minute)
	if n := s.srv.queueLen(queueKeyOf(s)); n != 0 {
		t.Fatalf("survivor did not expire on its own clock: %d left", n)
	}
	if !s.srv.releaseWatcherIfIdle(queueKeyOf(s)) {
		t.Fatal("watcher did not release once the queue drained")
	}
}

func TestQueueWatcherDispatchFinishThenEnqueue(t *testing.T) {
	s, clk := newFakeClockServer(t, 30*time.Minute)
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	q1 := parkPrompt(t, s, c, "first", "cm-df1", nil)
	q2 := parkPrompt(t, s, c, "second", "cm-df2", nil)

	item, _, ok := s.srv.queueClaimNext(queueKeyOf(s))
	if !ok || item.QueueID != q1.QueueID {
		t.Fatalf("claim = %+v ok=%v", item, ok)
	}
	s.srv.queueFinishDispatch(q1.QueueID)

	// A late arrival parks behind q2 while dispatch is between items.
	s.srv.qmu.Lock()
	s.srv.queueParkLocked(queueKeyOf(s), queuedPrompt{
		QueueID: "q-probe-df", ClientMessageID: "cm-df3", Text: "third",
		Key: queueKeyOf(s), enqueuedAt: clk.Now(),
	})
	s.srv.qmu.Unlock()

	if s.srv.releaseWatcherIfIdle(queueKeyOf(s)) {
		t.Fatal("watcher released while items remain after a dispatch finish")
	}
	snap, _ := s.srv.queueSnapshot(queueKeyOf(s))
	if len(snap) != 2 || snap[0].QueueID != q2.QueueID || snap[0].State != "queued" {
		t.Fatalf("snapshot = %+v, want [q2 queued, late queued]", snap)
	}
	// The surviving watcher drains the rest in FIFO order.
	s.srv.dispatchQueue(queueKeyOf(s), protocol.SourceDesktop, srvCID)
	got := stubPrompts(s.engine)
	if len(got) != 2 || got[0] != "second|0" || got[1] != "third|0" {
		t.Fatalf("prompts = %v, want [second third]", got)
	}
}

func TestQueueWatcherOwnershipNeverDuplicated(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	s.srv.queueTimeout = time.Hour
	setBusy(s.engine, 1000000, acp.BusyReasonRunningStep)
	key := queueKeyOf(s)

	const workers = 8
	const rounds = 60
	var wg sync.WaitGroup
	var mu sync.Mutex
	survivors := map[string]string{} // queueID -> text, never canceled
	violation := make(chan string, 1)
	done := make(chan struct{})

	// Sampler: at every quiescent lock hold, a non-empty queue must have
	// an owner. This is the A02 invariant checked continuously.
	go func() {
		for {
			select {
			case <-done:
				return
			default:
			}
			s.srv.qmu.Lock()
			bad := len(s.srv.queues[key]) > 0 && !s.srv.qwatch[key]
			s.srv.qmu.Unlock()
			if bad {
				select {
				case violation <- "non-empty queue without a watcher":
				default:
				}
				return
			}
		}
	}()

	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for r := 0; r < rounds; r++ {
				id := fmt.Sprintf("q-hammer-%d-%d", w, r)
				text := fmt.Sprintf("hammer-%d-%d", w, r)
				s.srv.qmu.Lock()
				s.srv.queueParkLocked(key, queuedPrompt{
					QueueID: id, ClientMessageID: id, Text: text, Key: key,
					enqueuedAt: time.Now(),
				})
				cancel := r%3 == 0 // churn: withdraw every third item
				if cancel {
					s.srv.queueCancelOneLocked(key, id)
				}
				s.srv.qmu.Unlock()
				if !cancel {
					mu.Lock()
					survivors[id] = text
					mu.Unlock()
				}
			}
		}(w)
	}
	wg.Wait()
	close(done)
	select {
	case v := <-violation:
		t.Fatalf("ownership invariant violated during churn: %s", v)
	default:
	}

	// Drain through the real dispatcher: every survivor exactly once —
	// a duplicated watcher would double-send.
	s.srv.dispatchQueue(key, protocol.SourceDesktop, srvCID)
	got := stubPrompts(s.engine)
	want := make([]string, 0, len(survivors))
	for _, text := range survivors {
		want = append(want, text+"|0")
	}
	sort.Strings(got)
	sort.Strings(want)
	if fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("dispatched set mismatch:\n got=%v\nwant=%v", got, want)
	}
}

func TestClaimRechecksDeadlineBetweenTurns(t *testing.T) {
	s, clock := newFakeClockServer(t, time.Minute)
	key := queueKeyOf(s)
	park := func(id string) {
		s.srv.qmu.Lock()
		defer s.srv.qmu.Unlock()
		s.srv.queueParkLocked(key, queuedPrompt{QueueID: id, Key: key, Text: id, enqueuedAt: clock.Now()})
	}
	claim := func(want string) {
		item, _, ok := s.srv.claimLive(key, protocol.SourceDesktop, srvCID)
		if !ok || item.QueueID != want {
			t.Fatalf("claimed %v want %s", item, want)
		}
	}
	park("A")
	park("B")
	claim("A")
	clock.Advance(45 * time.Second)
	park("C")
	clock.Advance(15 * time.Second)
	claim("C")
	if s.srv.qTomb["B"].outcome != QueueReasonTimeout {
		t.Fatal("missing timeout")
	}
}
