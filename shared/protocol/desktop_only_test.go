package protocol

// The single-source contract shared by the bridge, the doctor probe and the
// phone: desktop is the only valid source, it owns the antigravity data root,
// and its launch argv is the one the daemon uses. If these drift, the doctor
// can report green while every daemon start fails.

import (
	"strings"
	"testing"
)

func TestDesktopOnlySource(t *testing.T) {
	if !SourceDesktop.Valid() {
		t.Fatal("desktop must be valid")
	}
	// The retired cli value and anything else are rejected, never coerced.
	for _, bad := range []Source{"cli", "", "ftp", "Desktop"} {
		if bad.Valid() {
			t.Fatalf("%q must not be a valid source", bad)
		}
	}

	if got := SourceDesktop.AppDataDir(); got != "antigravity" {
		t.Fatalf("AppDataDir = %q, want antigravity", got)
	}
	if got := SourceDesktop.DirName(); got != "antigravity" {
		t.Fatalf("DirName = %q, want antigravity", got)
	}

	// The doctor probes with exactly this argv; the daemon launches with it.
	want := []string{"acp", "--app-data-dir", "antigravity", "--process-per-session"}
	got := SourceDesktop.ACPArgs()
	if len(got) != len(want) {
		t.Fatalf("ACPArgs = %v, want %v", got, want)
	}
	if strings.Join(got, " ") != strings.Join(want, " ") {
		t.Fatalf("ACPArgs = %v, want %v", got, want)
	}
}
