package server

import (
	"os"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// A17: an empty first scan must still prime the baseline — the first
// session created afterwards emits sessions_dirty immediately instead
// of being swallowed as "not primed yet".
func TestScanEmptyPrimeThenFirstSessionEmits(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.GenDir = t.TempDir() // no transcripts at all
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	s.srv.scanTick() // empty prime #1
	s.srv.scanTick() // empty prime #2 must not lose the primed state
	if got := framesOfType(drainFrames(c, 200*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 0 {
		t.Fatalf("empty scans emitted: %v", got)
	}

	writeFakeTranscript(t, s.srv.cfg.GenDir, srvCID, "first\n")
	s.srv.scanTick()
	dirty := framesOfType(drainFrames(c, 300*time.Millisecond), protocol.ServerSessionsDirty)
	if len(dirty) != 1 {
		t.Fatalf("first session after empty prime emitted %d dirty frames, want 1", len(dirty))
	}
	if dirty[0].CID != srvCID {
		t.Fatalf("dirty cid = %q, want %s", dirty[0].CID, srvCID)
	}
}

// A17: a throttled change is not lost — the baseline only advances when
// the frame is actually emitted, so the next tick after the throttle
// window re-offers it (once).
func TestScanThrottledChangeIsRetained(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.GenDir = t.TempDir()
	c := newFakeClient(s.srv)
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	defer c.close()

	path := writeFakeTranscript(t, s.srv.cfg.GenDir, srvCID, "one\n")
	s.srv.scanTick() // prime with the session present

	appendLine := func(text string, ahead time.Duration) {
		f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = f.WriteString(text)
		f.Close()
		stamp := time.Now().Add(ahead)
		if err := os.Chtimes(path, stamp, stamp); err != nil {
			t.Fatal(err)
		}
	}

	appendLine("two\n", 10*time.Second)
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 300*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 1 {
		t.Fatalf("first change emitted %d, want 1", len(got))
	}

	// Second change inside the 1.5s throttle: held, not dropped.
	appendLine("three\n", 11*time.Second)
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 200*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 0 {
		t.Fatalf("throttled change emitted early: %v", got)
	}

	time.Sleep(1600 * time.Millisecond)
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 300*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 1 {
		t.Fatalf("retained change after throttle emitted %d, want 1", len(got))
	}
	// And it is not repeated after that.
	s.srv.scanTick()
	if got := framesOfType(drainFrames(c, 200*time.Millisecond), protocol.ServerSessionsDirty); len(got) != 0 {
		t.Fatalf("retained change repeated: %v", got)
	}
}
