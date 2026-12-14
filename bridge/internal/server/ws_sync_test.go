package server

// Phase 8 WS layer: the 1.5s watcher with its 1.2s debounce / 4s ceiling,
// the 40-message history_sync cap, unsubscribe cleanup, the sessions_dirty
// scanner, and the 3-second anti-collision guard (block, then force).

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

func drainFrames(c *wsClient, wait time.Duration) []protocol.ServerFrame {
	var out []protocol.ServerFrame
	// Hard cap: a chatty watcher must not extend the wait forever. Frames
	// already queued in the same burst are still collected.
	hardEnd := time.Now().Add(wait)
	quiet := time.Now().Add(wait)
	for time.Now().Before(hardEnd) && time.Now().Before(quiet) {
		select {
		case f := <-c.send:
			out = append(out, f)
			quiet = time.Now().Add(30 * time.Millisecond)
		case <-time.After(10 * time.Millisecond):
		}
	}
	return out
}

func framesOfType(frames []protocol.ServerFrame, typ string) []protocol.ServerFrame {
	var out []protocol.ServerFrame
	for _, f := range frames {
		if f.Type == typ {
			out = append(out, f)
		}
	}
	return out
}

func newFakeClient(srv *Server) *wsClient {
	return &wsClient{
		srv: srv, send: make(chan protocol.ServerFrame, 64),
		subs: map[string]bool{}, ticks: map[string]bool{},
		syncTicks: map[string]bool{}, closed: make(chan struct{}),
	}
}

func TestSyncDebouncerRestsThenForces(t *testing.T) {
	t0 := time.Now()
	a := transcriptStamp{source: protocol.SourceDesktop, cid: "c1", mtimeMs: 1, size: 10}
	b := transcriptStamp{source: protocol.SourceDesktop, cid: "c1", mtimeMs: 2, size: 20}
	d := &syncDebouncer{}
	if d.observe(t0, a, true, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("due at first sighting")
	}
	if d.observe(t0.Add(time.Second), a, true, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("due before the signature rested 1.2s")
	}
	if !d.observe(t0.Add(1300*time.Millisecond), a, true, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("not due after the signature rested")
	}

	// A burst that never rests is forced at the 4s ceiling.
	d.reset()
	if d.observe(t0, a, true, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("burst: due at first sighting")
	}
	for i := 1; i <= 3; i++ {
		if d.observe(t0.Add(time.Duration(i)*time.Second), b, true, 1200*time.Millisecond, 4*time.Second) {
			t.Fatalf("burst: due early at +%ds", i)
		}
		b.mtimeMs++
		b.size++
	}
	if !d.observe(t0.Add(4100*time.Millisecond), b, true, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("burst: 4s ceiling did not force a sync")
	}

	// Without a stat signature the fallback is a plain first-seen delay.
	d.reset()
	if d.observe(t0, transcriptStamp{}, false, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("no-sig: due immediately")
	}
	if !d.observe(t0.Add(1300*time.Millisecond), transcriptStamp{}, false, 1200*time.Millisecond, 4*time.Second) {
		t.Fatal("no-sig: not due after the delay")
	}
}

func TestHistorySyncFrameCapsAtForty(t *testing.T) {
	var added []protocol.Message
	for i := 1; i <= 55; i++ {
		added = append(added, protocol.Message{ID: string(rune('a' + i%26)), Seq: int64(i)})
	}
	f := historySyncFrame(protocol.SourceDesktop, "c1", added, 55, 99, false)
	if !f.Truncated {
		t.Fatal("55 messages must truncate")
	}
	if len(f.Messages) != 40 || f.Messages[0].Seq != 16 || f.Messages[39].Seq != 55 {
		t.Fatalf("capped frame = %d msgs first=%d last=%d", len(f.Messages), f.Messages[0].Seq, f.Messages[len(f.Messages)-1].Seq)
	}
	small := historySyncFrame(protocol.SourceDesktop, "c1", added[:3], 3, 0, false)
	if small.Truncated || len(small.Messages) != 3 {
		t.Fatalf("small frame mangled: %+v", small)
	}
	if f.Type != protocol.ServerHistorySync || f.TotalSeq != 55 || f.LastAssistantAt != 99 {
		t.Fatalf("frame header lost: %+v", f)
	}
}

// A stale baseline rides the frame and the wire: the phone replaces the whole
// conversation instead of upserting the three rows of a rewritten file into a
// cache still holding the hundred the file used to have.
func TestHistorySyncFrameCarriesStaleBaseline(t *testing.T) {
	msgs := []protocol.Message{
		{ID: "c1-1-user", Role: protocol.RoleUser, Text: "重写后", Seq: 1},
		{ID: "c1-2-assistant", Role: protocol.RoleAssistant, Text: "答一", Seq: 2},
		{ID: "c1-3-assistant", Role: protocol.RoleAssistant, Text: "答二", Seq: 3},
	}
	f := historySyncFrame(protocol.SourceDesktop, "c1", msgs, 3, 0, true)
	if !f.StaleBaseline {
		t.Fatal("stale_baseline not set on the frame")
	}
	if f.TotalSeq != 3 || len(f.Messages) != 3 || f.Truncated {
		t.Fatalf("stale frame = %+v", f)
	}
	body, err := json.Marshal(f)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(body), `"stale_baseline":true`) {
		t.Fatalf("wire form lost the bit: %s", body)
	}
	// An ordinary increment must stay byte-identical to what older clients
	// already understand: no key at all.
	plain, err := json.Marshal(historySyncFrame(protocol.SourceDesktop, "c1", msgs[2:], 3, 0, false))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(plain), "stale_baseline") {
		t.Fatalf("ordinary increment grew the key: %s", plain)
	}
}

// The watcher path must pass the bit through: the engine says the file was
// rewritten, the frame that reaches the phone says so too.
func TestWatcherFolderPassesStaleBaselineThrough(t *testing.T) {
	s := newTestServer(t)
	s.engine.mu.Lock()
	s.engine.refreshChanged = true
	s.engine.refreshStale = true
	s.engine.refreshTotal = 3
	s.engine.refreshAdded = []protocol.Message{
		{ID: "c1-1-user", Role: protocol.RoleUser, Text: "重写后", Seq: 1},
		{ID: "c1-2-assistant", Role: protocol.RoleAssistant, Text: "答一", Seq: 2},
		{ID: "c1-3-assistant", Role: protocol.RoleAssistant, Text: "答二", Seq: 3},
	}
	s.engine.mu.Unlock()

	added, total, last, changed, stale, err := s.engine.RefreshIfExternalChanged(
		context.Background(), protocol.SourceDesktop, "c1")
	if err != nil || !changed || !stale || total != 3 || len(added) != 3 {
		t.Fatalf("engine refresh = changed:%v stale:%v total:%d n:%d err:%v", changed, stale, total, len(added), err)
	}
	f := s.srv.historySyncFrame(protocol.SourceDesktop, "c1", added, total, last, stale)
	if !f.StaleBaseline {
		t.Fatal("the server's frame builder dropped the bit")
	}
}

func TestExternalBusyGuardBlocksThenForcePasses(t *testing.T) {
	s := newTestServer(t)
	s.engine.mu.Lock()
	s.engine.externalActive = true
	s.engine.refreshChanged = true
	s.engine.refreshAdded = []protocol.Message{{ID: "mx", Role: protocol.RoleAssistant, Text: "电脑端新回复", Seq: 2}}
	s.engine.refreshTotal = 2
	s.engine.mu.Unlock()

	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	prompt := protocol.ClientFrame{Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: "你好"}

	s.srv.dispatch(c, prompt)
	frames := drainFrames(c, 300*time.Millisecond)
	busy := framesOfType(frames, protocol.ServerExternalBusy)
	if len(busy) != 1 {
		t.Fatalf("expected one external_busy, got %v", framesOfType(frames, protocol.ServerExternalBusy))
	}
	if busy[0].Text != "你好" {
		t.Fatalf("held draft not echoed back: %q", busy[0].Text)
	}
	if len(framesOfType(frames, protocol.ServerHistorySync)) != 1 {
		t.Fatalf("guard did not sync the external reply first: %v", frames)
	}
	s.engine.mu.Lock()
	prompts := len(s.engine.prompts)
	calls := s.engine.refreshCalls
	s.engine.mu.Unlock()
	if prompts != 0 {
		t.Fatal("blocked prompt reached the engine")
	}
	if calls != 1 {
		t.Fatalf("refresh calls = %d, want 1", calls)
	}

	// force=true passes (after its own refresh) and reaches the engine.
	force := prompt
	force.Force = true
	s.srv.dispatch(c, force)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		s.engine.mu.Lock()
		n := len(s.engine.prompts)
		s.engine.mu.Unlock()
		if n == 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	s.engine.mu.Lock()
	n := len(s.engine.prompts)
	s.engine.mu.Unlock()
	if n != 1 {
		t.Fatalf("forced prompt never reached the engine (%d prompts)", n)
	}
	if got := framesOfType(drainFrames(c, 200*time.Millisecond), protocol.ServerExternalBusy); len(got) != 0 {
		t.Fatalf("forced prompt still blocked: %v", got)
	}

	// Idle host: no block, and no refresh spent.
	s.engine.mu.Lock()
	s.engine.externalActive = false
	before := s.engine.refreshCalls
	s.engine.mu.Unlock()
	s.srv.dispatch(c, prompt)
	drainFrames(c, 200*time.Millisecond)
	s.engine.mu.Lock()
	after := s.engine.refreshCalls
	s.engine.mu.Unlock()
	if after != before {
		t.Fatalf("idle host spent a refresh (%d -> %d)", before, after)
	}
}

func TestSyncWatcherEmitsHistorySyncAndUnsubscribeExits(t *testing.T) {
	s := newTestServer(t)
	s.srv.syncPoll = 5 * time.Millisecond
	s.srv.syncDebounce = 10 * time.Millisecond
	s.srv.syncMaxDelay = 50 * time.Millisecond
	s.engine.mu.Lock()
	s.engine.externalChanged = true
	s.engine.refreshChanged = true
	s.engine.refreshAdded = []protocol.Message{{ID: "w1", Role: protocol.RoleAssistant, Text: "外部回复", Seq: 7}}
	s.engine.refreshTotal = 7
	s.engine.refreshLast = 4242
	s.engine.mu.Unlock()

	c := newFakeClient(s.srv)
	key := string(protocol.SourceDesktop) + "|" + srvCID
	c.subs[key] = true
	c.syncTicks[key] = true
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()
	go s.srv.syncWatcher(c, key, protocol.SourceDesktop, srvCID)

	frames := drainFrames(c, 2*time.Second)
	syncs := framesOfType(frames, protocol.ServerHistorySync)
	if len(syncs) == 0 {
		t.Fatal("watcher never emitted history_sync")
	}
	if syncs[0].TotalSeq != 7 || syncs[0].LastAssistantAt != 4242 || len(syncs[0].Messages) != 1 {
		t.Fatalf("watcher frame lost its payload: %+v", syncs[0])
	}

	// Unsubscribe: the watcher exits and clears its own slot flag.
	s.srv.unsubscribe(c, protocol.ClientFrame{Type: protocol.ClientUnsubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	c.mu.Lock()
	_, stillSubbed := c.subs[key]
	c.mu.Unlock()
	if stillSubbed {
		t.Fatal("unsubscribe left the subscription in place")
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		c.mu.Lock()
		_, flagged := c.syncTicks[key]
		c.mu.Unlock()
		if !flagged {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("sync watcher did not exit (and clear its flag) after unsubscribe")
}

func writeFakeTranscript(t *testing.T, gen, cid, body string) string {
	t.Helper()
	dir := filepath.Join(gen, "antigravity", "brain", cid, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "transcript.jsonl")
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestSessionsDirtyScannerPrimesThenEmits(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.GenDir = s.gen
	path := writeFakeTranscript(t, s.gen, srvCID, "one\n")
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	s.srv.scanTick() // primes silently
	if got := drainFrames(c, 100*time.Millisecond); len(got) != 0 {
		t.Fatalf("priming tick emitted: %v", got)
	}

	s.engine.mu.Lock()
	s.engine.stubLastAssistant = 777
	s.engine.mu.Unlock()
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.WriteString("two\n")
	f.Close()
	stamp := time.Now().Add(10 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}
	s.srv.scanTick()
	frames := drainFrames(c, 300*time.Millisecond)
	dirty := framesOfType(frames, protocol.ServerSessionsDirty)
	if len(dirty) != 1 {
		t.Fatalf("expected one sessions_dirty, got %v", frames)
	}
	if dirty[0].CID != srvCID || dirty[0].Source != protocol.SourceDesktop ||
		dirty[0].UpdatedMs != stamp.UnixMilli() || dirty[0].LastAssistantAt != 777 {
		t.Fatalf("dirty frame wrong: %+v", dirty[0])
	}

	// Immediate repeat inside the 1.5s throttle stays silent.
	f2, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f2.WriteString("three\n")
	f2.Close()
	stamp2 := stamp.Add(time.Second)
	_ = os.Chtimes(path, stamp2, stamp2)
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 200*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 0 {
		t.Fatalf("throttled repeat emitted: %v", got)
	}
}

func TestSessionsDirtyScannerSkipsOwnWrites(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.GenDir = s.gen
	path := writeFakeTranscript(t, s.gen, srvCID, "one\n")
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	s.srv.scanTick() // prime
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.WriteString("own turn wrote this\n")
	f.Close()
	stamp := time.Now().Add(10 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}
	s.engine.mu.Lock()
	s.engine.stubLastBridge = stamp.UnixMilli() // bridge write covers this mtime
	s.engine.mu.Unlock()
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 300*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 0 {
		t.Fatalf("phone's own write emitted sessions_dirty: %v", got)
	}
}

func TestSessionsDirtyReachesSubscribedClientAndStampsUnloadedAssistantUnknown(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.GenDir = s.gen
	path := writeFakeTranscript(t, s.gen, srvCID, "one\n")
	c := newFakeClient(s.srv)
	// Subscribed to a DIFFERENT chat: sessions_dirty is list-level and must still arrive.
	c.subs[string(protocol.SourceDesktop)+"|other-cid"] = true
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	s.srv.scanTick() // prime
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.WriteString("two\n")
	f.Close()
	stamp := time.Now().Add(10 * time.Second)
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}
	// Engine has never loaded this session (LastAssistantAt == 0):
	// activity must not be stamped as an assistant reply (A17) — the
	// mtime still rides along as UpdatedMs for ordering.
	s.srv.scanTick()
	dirty := framesOfType(drainFrames(c, 300*time.Millisecond), protocol.ServerSessionsDirty)
	if len(dirty) != 1 {
		t.Fatalf("sessions_dirty filtered out while viewing another chat: %v", dirty)
	}
	if dirty[0].LastAssistantAt != 0 {
		t.Fatalf("unloaded session LastAssistantAt = %d, want 0 (unknown)", dirty[0].LastAssistantAt)
	}
	if dirty[0].UpdatedMs != stamp.UnixMilli() {
		t.Fatalf("UpdatedMs = %d, want the mtime %d", dirty[0].UpdatedMs, stamp.UnixMilli())
	}
}

func TestQueueHistorySyncCarriesTimelineVersion(t *testing.T) {
	s := newTestServer(t)
	s.srv.queuePoll = 10 * time.Millisecond
	s.srv.queueSettle = 15 * time.Millisecond
	c := newFakeClient(s.srv)
	c.subs[string(protocol.SourceDesktop)+"|"+srvCID] = true
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	s.engine.mu.Lock()
	s.engine.timelineVersion = protocol.TimelineVersionTranscript
	s.engine.refreshChanged = true
	s.engine.refreshTotal = 4
	s.engine.refreshAdded = []protocol.Message{{ID: "m4", Role: protocol.RoleAssistant, Text: "done", Seq: 4}}
	s.engine.busyLeft = 0
	s.engine.mu.Unlock()

	s.srv.enqueueOnBusy(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID,
		Text: "queued turn", ClientMessageID: "cm-q1",
	}, "desktop_running_step")

	frames := drainFrames(c, 300*time.Millisecond)
	syncs := framesOfType(frames, protocol.ServerHistorySync)
	if len(syncs) == 0 {
		t.Fatalf("expected history_sync from queue path, got %v", frames)
	}
	for i, f := range syncs {
		if f.TimelineVersion != protocol.TimelineVersionTranscript {
			t.Fatalf("queue history_sync[%d] timeline_version = %d, want %d", i, f.TimelineVersion, protocol.TimelineVersionTranscript)
		}
	}
}
