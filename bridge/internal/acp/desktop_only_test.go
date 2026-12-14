package acp

// Desktop-only regression tests: Availability() must report exactly one source
// and launch exactly one process, with the desktop --app-data-dir.

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// TestLoadPendingDropsRetiredSource pins the startup filter: records an older
// bridge persisted for the retired cli source are unanswerable now, so they must
// not come back as cards on the phone.
func TestLoadPendingDropsRetiredSource(t *testing.T) {
	const cid = "12345678-1111-2222-3333-444444444444"
	state := t.TempDir()
	now := time.Now().UnixMilli()
	records := []pendingRecord{{
		ID: "p-legacy", Kind: "permission", Source: protocol.Source("cli"), CID: cid,
		Perm:      protocol.PermissionRequest{ID: "p-legacy", Source: protocol.Source("cli"), SessionID: cid, ToolName: "run_command"},
		CreatedAt: now,
	}, {
		ID: "p-desktop", Kind: "permission", Source: protocol.SourceDesktop, CID: cid,
		Perm:      protocol.PermissionRequest{ID: "p-desktop", Source: protocol.SourceDesktop, SessionID: cid, ToolName: "run_command"},
		CreatedAt: now,
	}}
	b, err := json.Marshal(records)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(state, "pending.json"), b, 0o600); err != nil {
		t.Fatal(err)
	}

	m := NewManager(Options{GenDir: t.TempDir(), StateDir: state, IdleTimeout: time.Minute})
	t.Cleanup(m.Close)

	m.mu.Lock()
	_, legacy := m.pending["p-legacy"]
	desktop, ok := m.pending["p-desktop"]
	m.mu.Unlock()
	if legacy {
		t.Fatal("retired-source record survived loadPending")
	}
	if !ok || desktop.Source != protocol.SourceDesktop {
		t.Fatalf("desktop record not restored: %+v", desktop)
	}
}

func TestAvailabilityIsDesktopOnly(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	infos := m.Availability(ctx)
	if len(infos) != 1 {
		t.Fatalf("availability entries = %d (%+v), want 1", len(infos), infos)
	}
	if infos[0].Source != protocol.SourceDesktop {
		t.Fatalf("availability source = %q, want desktop", infos[0].Source)
	}
	if !infos[0].Available {
		t.Fatalf("desktop unavailable: %s", infos[0].Unavailable)
	}

	// Only one source state exists, so nothing can spawn a second process.
	m.mu.Lock()
	states := len(m.sources)
	m.mu.Unlock()
	if states != 1 {
		t.Fatalf("source states = %d, want 1 (desktop only)", states)
	}

	ss := m.sourceState(protocol.SourceDesktop)
	ss.bootMu.Lock()
	c := ss.client
	ss.bootMu.Unlock()
	if c == nil {
		t.Fatal("availability left no live desktop connection")
	}

	// argv = <exe> acp --app-data-dir antigravity --process-per-session
	want := []string{"acp", "--app-data-dir", "antigravity", "--process-per-session"}
	args := c.cmd.Args
	if len(args) != len(want)+1 {
		t.Fatalf("argv = %v, want %v after the exe", args, want)
	}
	for i, w := range want {
		if args[i+1] != w {
			t.Fatalf("argv[%d] = %q, want %q (full %v)", i+1, args[i+1], w, args)
		}
	}
}
