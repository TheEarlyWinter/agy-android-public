package acp

// Real-agent integration check. It is skipped unless AGY_REAL_ACP=1 so the
// normal `go test ./...` stays offline and deterministic:
//
//	AGY_REAL_ACP=1 go test ./internal/acp -run TestRealAgently -v
//
// It only does read-only things: initialize, session/list and session/load of
// an existing session. No session is created and no prompt is sent.

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

func TestRealAgently(t *testing.T) {
	if os.Getenv("AGY_REAL_ACP") != "1" {
		t.Skip("set AGY_REAL_ACP=1 to run against the real agy binary")
	}
	exe := os.Getenv("AGY_EXE")
	if exe == "" {
		exe = "agy.exe"
	}
	home, err := os.UserHomeDir()
	if err != nil {
		t.Fatal(err)
	}
	gen := filepath.Join(home, ".gemini")

	m := NewManager(Options{
		Exe:         exe,
		GenDir:      gen,
		StateDir:    t.TempDir(),
		IdleTimeout: time.Minute,
	})
	defer m.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()

	infos := m.Availability(ctx)
	for _, info := range infos {
		t.Logf("source %s available=%v reason=%q", info.Source, info.Available, info.Unavailable)
	}
	desktop := infos[0]
	if !desktop.Available {
		t.Fatalf("desktop source unavailable: %s", desktop.Unavailable)
	}

	list, err := m.List(ctx, protocol.SourceDesktop)
	if err != nil {
		t.Fatalf("session/list: %v", err)
	}
	if len(list) == 0 {
		t.Skip("no desktop sessions on this machine to replay")
	}
	t.Logf("session/list returned %d sessions, newest %q (%s)", len(list), list[0].Title, list[0].CID)

	hist, err := m.History(ctx, protocol.SourceDesktop, list[0].CID)
	if err != nil {
		t.Fatalf("session/load: %v", err)
	}
	if hist.Config == nil || len(hist.Config.Models) == 0 {
		t.Fatal("session/load returned no model catalog")
	}
	for _, model := range hist.Config.Models {
		if !strings.HasPrefix(model.ID, "gemini-") {
			t.Fatalf("non-Gemini model leaked from the real agent: %s", model.ID)
		}
	}
	if len(hist.Messages) == 0 {
		t.Fatal("session/load replayed no messages")
	}
	t.Logf("session/load: %d messages, %d gemini models, thought=%q mode=%q",
		len(hist.Messages), len(hist.Config.Models), hist.Config.ThoughtLevel, hist.Config.Mode)
}
