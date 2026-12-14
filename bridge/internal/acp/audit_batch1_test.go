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

// A05: a desktop write that landed after the snapshot was synced (and
// that the watcher has not polled yet) must be reconciled at the send
// boundary — inside attach, under the wire lock, before session/prompt —
// even though Prompt has already raised busy for this turn.
func TestPromptReconcilesExternalChangeBeforeSending(t *testing.T) {
	rec := newRecorder()
	gen := t.TempDir()
	closeOut := filepath.Join(t.TempDir(), "closes.txt")
	loadOut := filepath.Join(t.TempDir(), "loads.txt")
	m := externalTestManager(t, rec, gen,
		"ACP_FAKE_CLOSE_OUT="+closeOut, "ACP_FAKE_LOAD_OUT="+loadOut)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// v1.3.1: reads no longer attach a worker (the reader serves the
	// timeline), so the send boundary is reached by an actual turn — which is
	// also the only way acpSyncedSig gets a value worth comparing.
	path := writeTranscript(t, gen, fakeCID, recordLine(t, userRecord("第一句")))
	done, perm := startTurn(t, m, rec, "你好")
	finishTurn(t, m, rec, perm, done)
	loadsBefore := countLines(t, loadOut)
	if loadsBefore == 0 {
		t.Fatal("the first turn never attached a worker")
	}
	if m.ExternalChanged(protocol.SourceDesktop, fakeCID) {
		t.Fatal("the bridge's own turn was reported as an external change")
	}

	// Desktop writes behind the bridge's back; no watcher poll runs.
	appendBody(t, path, recordLine(t, plannerRecord(9, "", "电脑端新回复")))
	stamp := time.Now().Add(30 * time.Second) // older than any 3s hint once settled
	if err := os.Chtimes(path, stamp, stamp); err != nil {
		t.Fatal(err)
	}

	done, perm = startTurn(t, m, rec, "再说一句")
	finishTurn(t, m, rec, perm, done)

	if b, _ := os.ReadFile(closeOut); !strings.Contains(string(b), "close "+fakeCID) {
		t.Fatalf("prompt did not close the stale worker: %q", b)
	}
	if n := countLines(t, loadOut); n <= loadsBefore {
		t.Fatalf("prompt did not reload before sending: loads = %d (was %d)", n, loadsBefore)
	}
	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("history after prompt: %v", err)
	}
	if indexOfMessage(hist.Messages, "电脑端新回复") < 0 {
		t.Fatalf("reconciled history lost the desktop reply: %+v", hist.Messages)
	}
}

// A05: markBridgeWrite must not stamp signatures for a turn that never
// issued its prompt — that would bless unchecked external writes as
// bridge-synced and blind the watcher.
func TestMarkBridgeWriteSkipsUnissuedTurn(t *testing.T) {
	m := NewManager(Options{Exe: os.Args[0], GenDir: t.TempDir(), StateDir: t.TempDir(), IdleTimeout: time.Minute})
	defer m.Close()
	s := &sessionState{source: protocol.SourceDesktop, cid: fakeCID}

	s.promptIssued.Store(false)
	m.markBridgeWrite(protocol.SourceDesktop, fakeCID, s)
	if _, has := s.acpSyncedSnapshot(); has {
		t.Fatal("unissued turn marked a synced signature")
	}
	if bs := s.bridgeSigSnapshot(); bs.valid {
		t.Fatal("unissued turn marked a bridge signature")
	}

	s.promptIssued.Store(true)
	m.markBridgeWrite(protocol.SourceDesktop, fakeCID, s)
	if _, has := s.acpSyncedSnapshot(); !has {
		t.Fatal("issued turn did not record its bridge write")
	}
}
