package acp

// v1.5.0, F5: the phone's pin / alias / archive table. These tests pin down
// the three properties the feature must never lose:
//
//  1. the metadata survives a bridge restart (atomic tmp+rename), and a
//     corrupt file is just "nothing pinned yet";
//  2. archive is a FLAG — no brain/<cid> file is ever moved or removed;
//  3. the list merge keeps the host's own title, adds the alias beside it,
//     and orders pinned sessions first.

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

const (
	metaCIDA = "11110000-aaaa-bbbb-cccc-000000000001"
	metaCIDB = "11110000-aaaa-bbbb-cccc-000000000002"
	metaCIDC = "11110000-aaaa-bbbb-cccc-000000000003"
)

func boolPtr(v bool) *bool       { return &v }
func strPtr(v string) *string    { return &v }

func newMetaManager(t *testing.T, gen, state string) *Manager {
	t.Helper()
	m := NewManager(Options{GenDir: gen, StateDir: state, IdleTimeout: time.Minute})
	t.Cleanup(m.Close)
	return m
}

// TestSessionMetaPersistsAcrossRestart is the "pin it, restart the bridge,
// it is still pinned" case, including that the write is atomic (the temp file
// is gone and the real file parses).
func TestSessionMetaPersistsAcrossRestart(t *testing.T) {
	state := t.TempDir()
	first := newSessionMetaStore(state)
	first.load()

	pinnedAt := time.UnixMilli(1_700_000_000_000)
	if _, err := first.patch(metaCIDA, SessionMetaPatch{
		Pinned:      boolPtr(true),
		CustomTitle: strPtr("  装修主对话  "),
	}, pinnedAt); err != nil {
		t.Fatalf("patch: %v", err)
	}
	if _, err := first.patch(metaCIDB, SessionMetaPatch{Archived: boolPtr(true)}, pinnedAt); err != nil {
		t.Fatalf("patch archive: %v", err)
	}

	path := filepath.Join(state, "session_meta.json")
	if _, err := os.Stat(path + ".tmp"); !os.IsNotExist(err) {
		t.Fatalf("temp file left behind after atomic write: %v", err)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read meta file: %v", err)
	}
	var onDisk map[string]SessionMeta
	if err := json.Unmarshal(raw, &onDisk); err != nil {
		t.Fatalf("meta file is not valid json: %v", err)
	}
	if got := onDisk[metaCIDA].CustomTitle; got != "装修主对话" {
		t.Fatalf("alias not trimmed on disk: %q", got)
	}

	// A fresh bridge, same state dir.
	second := newSessionMetaStore(state)
	second.load()
	got := second.get(metaCIDA)
	if !got.Pinned || got.PinnedAtMs != pinnedAt.UnixMilli() {
		t.Fatalf("pin did not survive restart: %+v", got)
	}
	if got.CustomTitle != "装修主对话" {
		t.Fatalf("alias did not survive restart: %q", got.CustomTitle)
	}
	if !second.get(metaCIDB).Archived {
		t.Fatal("archive flag did not survive restart")
	}
	if got := second.get(metaCIDC); got != (SessionMeta{}) {
		t.Fatalf("unknown session should read as zero, got %+v", got)
	}
}

// TestSessionMetaCorruptFileFallsBackEmpty: a truncated/hand-broken file must
// not take the session list down with it.
func TestSessionMetaCorruptFileFallsBackEmpty(t *testing.T) {
	state := t.TempDir()
	if err := os.WriteFile(filepath.Join(state, "session_meta.json"), []byte("{not json"), 0o600); err != nil {
		t.Fatal(err)
	}
	store := newSessionMetaStore(state)
	store.load()
	if n := len(store.snapshot()); n != 0 {
		t.Fatalf("corrupt file should load as empty, got %d entries", n)
	}
	// And the next patch rewrites a good file.
	if _, err := store.patch(metaCIDA, SessionMetaPatch{Pinned: boolPtr(true)}, time.Now()); err != nil {
		t.Fatalf("patch after corrupt load: %v", err)
	}
	reloaded := newSessionMetaStore(state)
	reloaded.load()
	if !reloaded.get(metaCIDA).Pinned {
		t.Fatal("rewritten file should carry the new pin")
	}
}

// TestSessionMetaConcurrentReadWrite is the -race case: the list path reads
// the table while the phone flips flags.
func TestSessionMetaConcurrentReadWrite(t *testing.T) {
	state := t.TempDir()
	m := newMetaManager(t, t.TempDir(), state)
	cids := []string{metaCIDA, metaCIDB, metaCIDC}

	var wg sync.WaitGroup
	for w := 0; w < 8; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < 20; i++ {
				cid := cids[(w+i)%len(cids)]
				_, _ = m.PatchSessionMeta(protocol.SourceDesktop, cid, SessionMetaPatch{
					Pinned:      boolPtr((w+i)%2 == 0),
					CustomTitle: strPtr(strings.Repeat("x", i%5)),
				})
			}
		}(w)
	}
	for r := 0; r < 4; r++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 40; i++ {
				rows := m.applySessionMeta([]protocol.SessionSummary{
					{CID: metaCIDA, UpdatedMs: 1},
					{CID: metaCIDB, UpdatedMs: 2},
					{CID: metaCIDC, UpdatedMs: 3},
				})
				if len(rows) != 3 {
					t.Errorf("merge lost rows: %d", len(rows))
					return
				}
				_ = m.meta.snapshot()
			}
		}()
	}
	wg.Wait()

	// The file must still be readable after all that contention.
	m2 := newSessionMetaStore(state)
	m2.load()
	if _, err := os.Stat(filepath.Join(state, "session_meta.json")); err != nil {
		t.Fatalf("meta file missing after concurrent writes: %v", err)
	}
}

// TestSanitizeCustomTitleTruncates: whitespace is trimmed, line breaks are
// flattened and an over-long alias is cut to 80 runes (never rejected, and
// never split mid-rune).
func TestSanitizeCustomTitleTruncates(t *testing.T) {
	if got := sanitizeCustomTitle("  hello  "); got != "hello" {
		t.Fatalf("trim: %q", got)
	}
	if got := sanitizeCustomTitle("  "); got != "" {
		t.Fatalf("blank should clear: %q", got)
	}
	if got := sanitizeCustomTitle("a\nb\r\nc\td"); got != "a b c d" {
		t.Fatalf("line breaks should flatten: %q", got)
	}
	long := strings.Repeat("汉", 200)
	got := sanitizeCustomTitle(long)
	if n := len([]rune(got)); n != maxCustomTitleRunes {
		t.Fatalf("expected %d runes, got %d", maxCustomTitleRunes, n)
	}
	if got != strings.Repeat("汉", maxCustomTitleRunes) {
		t.Fatal("truncation split a multi-byte rune")
	}
}

// TestSessionMetaPatchIsThreeState: nil fields leave a value alone, an empty
// title restores the host title, unpinning clears the pin timestamp.
func TestSessionMetaPatchIsThreeState(t *testing.T) {
	store := newSessionMetaStore(t.TempDir())
	store.load()
	at := time.UnixMilli(2_000)

	if _, err := store.patch(metaCIDA, SessionMetaPatch{
		Pinned:      boolPtr(true),
		CustomTitle: strPtr("别名"),
		Archived:    boolPtr(true),
	}, at); err != nil {
		t.Fatal(err)
	}
	// Only the title: pin and archive must be untouched.
	got, err := store.patch(metaCIDA, SessionMetaPatch{CustomTitle: strPtr("")}, at.Add(time.Second))
	if err != nil {
		t.Fatal(err)
	}
	if got.CustomTitle != "" {
		t.Fatalf("empty string should restore the host title, got %q", got.CustomTitle)
	}
	if !got.Pinned || !got.Archived {
		t.Fatalf("unrelated fields changed: %+v", got)
	}
	// Unpin clears the timestamp but keeps the archive flag.
	got, err = store.patch(metaCIDA, SessionMetaPatch{Pinned: boolPtr(false)}, at.Add(2*time.Second))
	if err != nil {
		t.Fatal(err)
	}
	if got.Pinned || got.PinnedAtMs != 0 {
		t.Fatalf("unpin should clear both flags: %+v", got)
	}
	if !got.Archived {
		t.Fatal("unpin must not unarchive")
	}
	// Clearing everything drops the record entirely.
	if _, err := store.patch(metaCIDA, SessionMetaPatch{Archived: boolPtr(false)}, at.Add(3*time.Second)); err != nil {
		t.Fatal(err)
	}
	if got := store.get(metaCIDA); got != (SessionMeta{}) {
		t.Fatalf("record should be dropped when nothing is set: %+v", got)
	}
}

// TestApplySessionMetaSortsPinnedFirst: pinned rows come first (newest pin
// first), the rest keep their UpdatedMs order, and Title is never rewritten.
func TestApplySessionMetaSortsPinnedFirst(t *testing.T) {
	m := newMetaManager(t, t.TempDir(), t.TempDir())
	rows := []protocol.SessionSummary{
		{CID: metaCIDA, Title: "宿主机标题 A", UpdatedMs: 100},
		{CID: metaCIDB, Title: "宿主机标题 B", UpdatedMs: 900},
		{CID: metaCIDC, Title: "宿主机标题 C", UpdatedMs: 500},
	}

	if _, err := m.meta.patch(metaCIDC, SessionMetaPatch{Pinned: boolPtr(true)}, time.UnixMilli(10)); err != nil {
		t.Fatal(err)
	}
	if _, err := m.meta.patch(metaCIDA, SessionMetaPatch{
		Pinned: boolPtr(true), CustomTitle: strPtr("我的别名"),
	}, time.UnixMilli(20)); err != nil {
		t.Fatal(err)
	}

	got := m.applySessionMeta(rows)
	if len(got) != 3 {
		t.Fatalf("merge lost rows: %d", len(got))
	}
	if got[0].CID != metaCIDA || got[1].CID != metaCIDC {
		t.Fatalf("pinned order wrong (newest pin first): %s, %s", got[0].CID, got[1].CID)
	}
	if got[2].CID != metaCIDB {
		t.Fatalf("unpinned row should keep UpdatedMs order: %s", got[2].CID)
	}
	if got[0].Title != "宿主机标题 A" {
		t.Fatalf("host title must be preserved, got %q", got[0].Title)
	}
	if got[0].CustomTitle != "我的别名" {
		t.Fatalf("alias not merged: %q", got[0].CustomTitle)
	}
	if got[2].CustomTitle != "" {
		t.Fatalf("unrenamed rows must not carry an alias: %q", got[2].CustomTitle)
	}
}

// TestListMergesSessionMetaFromBrain drives the real List() offline fallback:
// the brain directories supply the rows, session_meta.json supplies pin /
// alias / archive, and archived rows stay in the list (the phone filters).
func TestListMergesSessionMetaFromBrain(t *testing.T) {
	gen := t.TempDir()
	state := t.TempDir()
	for i, cid := range []string{metaCIDA, metaCIDB} {
		dir := filepath.Join(gen, "antigravity", "brain", cid, ".system_generated", "logs")
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		file := filepath.Join(dir, "transcript.jsonl")
		if err := os.WriteFile(file, []byte("{}\n"), 0o644); err != nil {
			t.Fatal(err)
		}
		stamp := time.Now().Add(time.Duration(i-2) * time.Hour)
		if err := os.Chtimes(file, stamp, stamp); err != nil {
			t.Fatal(err)
		}
	}

	m := newMetaManager(t, gen, state)
	if _, err := m.PatchSessionMeta(protocol.SourceDesktop, metaCIDA, SessionMetaPatch{
		Pinned: boolPtr(true), CustomTitle: strPtr("验收专用"),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := m.PatchSessionMeta(protocol.SourceDesktop, metaCIDB, SessionMetaPatch{
		Archived: boolPtr(true),
	}); err != nil {
		t.Fatal(err)
	}

	list, err := m.List(context.Background(), protocol.SourceDesktop)
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if len(list) != 2 {
		t.Fatalf("expected both sessions, got %d", len(list))
	}
	if list[0].CID != metaCIDA || !list[0].Pinned {
		t.Fatalf("pinned session should lead the list: %+v", list[0])
	}
	if list[0].CustomTitle != "验收专用" {
		t.Fatalf("alias lost on the list path: %q", list[0].CustomTitle)
	}
	if list[0].Title == "" || list[0].Title == "验收专用" {
		t.Fatalf("list must keep the host title next to the alias: %q", list[0].Title)
	}
	if !list[1].Archived {
		t.Fatalf("archived flag lost on the list path: %+v", list[1])
	}
}

// TestArchiveNeverTouchesSessionFiles is the red line: archiving, renaming
// and unpinning leave every byte of brain/<cid> exactly where it was.
func TestArchiveNeverTouchesSessionFiles(t *testing.T) {
	gen := t.TempDir()
	state := t.TempDir()
	brain := filepath.Join(gen, "antigravity", "brain", metaCIDA)
	logs := filepath.Join(brain, ".system_generated", "logs")
	if err := os.MkdirAll(logs, 0o755); err != nil {
		t.Fatal(err)
	}
	transcript := filepath.Join(logs, "transcript.jsonl")
	payload := []byte(`{"seq":1,"role":"user","text":"不许删我"}` + "\n")
	if err := os.WriteFile(transcript, payload, 0o644); err != nil {
		t.Fatal(err)
	}
	before := filepath.Walk(brain, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		return nil
	})
	if before != nil {
		t.Fatalf("walk: %v", before)
	}

	m := newMetaManager(t, gen, state)
	for _, patch := range []SessionMetaPatch{
		{Archived: boolPtr(true)},
		{CustomTitle: strPtr("改名了")},
		{Pinned: boolPtr(true)},
		{Pinned: boolPtr(false), Archived: boolPtr(false), CustomTitle: strPtr("")},
	} {
		if _, err := m.PatchSessionMeta(protocol.SourceDesktop, metaCIDA, patch); err != nil {
			t.Fatalf("patch %+v: %v", patch, err)
		}
	}

	if _, err := os.Stat(logs); err != nil {
		t.Fatalf("logs dir disappeared: %v", err)
	}
	if got, err := os.ReadFile(transcript); err != nil || string(got) != string(payload) {
		t.Fatalf("transcript changed: err=%v body=%q", err, got)
	}
	// Only the bridge's own state file was written.
	entries, err := os.ReadDir(gen + "/antigravity/brain")
	if err != nil || len(entries) != 1 || entries[0].Name() != metaCIDA {
		t.Fatalf("brain directory set changed: %v %v", entries, err)
	}
}
