package monitor

import (
	"bufio"
	"context"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"agy-android/shared/metrics"
	"agy-android/shared/protocol"
)

// realUsage is the exact envelope `agy usage --json` printed on this machine
// (agy 1.5.26), trimmed to the two groups that matter.
const realUsage = `{"conversation_id":"","status":"SUCCESS",
"response":"Gemini Models\tWeekly Limit Remaining\t34%\t2026-12-13T10:48:42Z\n",
"command":{"name":"usage","data":{"groups":[
 {"name":"Gemini Models","description":"Models within this group: ...","buckets":[
   {"id":"gemini-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":0.33906206488609314,"reset_time":"2026-12-13T10:48:42Z"},
   {"id":"gemini-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":0.5778913497924805,"reset_time":"2026-12-08T18:10:19Z"}]},
 {"name":"Claude and GPT models","description":"Models within this group: ...","buckets":[
   {"id":"3p-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z"},
   {"id":"3p-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z"}]}]}}}`

func TestParseUsageKeepsOnlyGemini(t *testing.T) {
	q, err := parseUsage([]byte(realUsage))
	if err != nil {
		t.Fatalf("parseUsage: %v", err)
	}
	if q.Weekly == nil || q.FiveHour == nil {
		t.Fatalf("both windows must be present: %+v", q)
	}
	if q.Weekly.RemainingPct != 33.9 {
		t.Errorf("weekly = %v, want 33.9", q.Weekly.RemainingPct)
	}
	if q.FiveHour.RemainingPct != 57.8 {
		t.Errorf("5h = %v, want 57.8", q.FiveHour.RemainingPct)
	}
	reset, err := time.Parse(time.RFC3339, "2026-12-13T10:48:42Z")
	if err != nil {
		t.Fatal(err)
	}
	if q.Weekly.ResetAtMs != reset.UnixMilli() {
		t.Errorf("reset = %d, want %d", q.Weekly.ResetAtMs, reset.UnixMilli())
	}
	if q.Weekly.ResetAt != "2026-12-13T10:48:42Z" {
		t.Errorf("raw reset string lost: %q", q.Weekly.ResetAt)
	}
}

func TestParseUsageRejectsMissingGeminiGroup(t *testing.T) {
	_, err := parseUsage([]byte(`{"status":"SUCCESS","command":{"data":{"groups":[]}}}`))
	if err == nil || !strings.Contains(err.Error(), "Gemini Models") {
		t.Fatalf("got %v", err)
	}
	if _, err := parseUsage([]byte(`not json`)); err == nil {
		t.Fatal("non-JSON must fail")
	}
}

func TestQuotaTTLAndForce(t *testing.T) {
	m := New(t.TempDir(), "agy.exe")
	now := time.Unix(1_800_000_000, 0)
	m.SetClock(func() time.Time { return now })
	calls := 0
	m.SetRunner(func(ctx context.Context, name string, args ...string) ([]byte, error) {
		calls++
		if name != "agy.exe" || strings.Join(args, " ") != "usage --json" {
			t.Fatalf("unexpected command %s %v", name, args)
		}
		return []byte(realUsage), nil
	})

	q1 := m.Quota(context.Background(), false)
	if q1.Error != "" || q1.Weekly.RemainingPct != 33.9 {
		t.Fatalf("first quota: %+v", q1)
	}
	// Within 60s the TTL must serve the cache.
	now = now.Add(30 * time.Second)
	_ = m.Quota(context.Background(), false)
	if calls != 1 {
		t.Fatalf("quota command ran %d times, want 1 inside the TTL", calls)
	}
	// Force bypasses the TTL.
	_ = m.Quota(context.Background(), true)
	if calls != 2 {
		t.Fatalf("force refresh did not run the command (calls=%d)", calls)
	}
	// And the TTL expiry refreshes on its own.
	now = now.Add(61 * time.Second)
	_ = m.Quota(context.Background(), false)
	if calls != 3 {
		t.Fatalf("expired TTL did not refresh (calls=%d)", calls)
	}
}

func TestQuotaErrorKeepsLastGoodNumbers(t *testing.T) {
	m := New(t.TempDir(), "agy.exe")
	now := time.Unix(1_800_000_000, 0)
	m.SetClock(func() time.Time { return now })
	ok := true
	m.SetRunner(func(ctx context.Context, name string, args ...string) ([]byte, error) {
		if ok {
			return []byte(realUsage), nil
		}
		return nil, errors.New("boom")
	})
	_ = m.Quota(context.Background(), true)
	ok = false
	now = now.Add(2 * time.Minute)
	q := m.Quota(context.Background(), false)
	if q.Weekly == nil || q.Weekly.RemainingPct != 33.9 {
		t.Fatalf("last good numbers were lost: %+v", q)
	}
	if !q.Stale || q.Error == "" {
		t.Fatalf("stale flag/error missing: %+v", q)
	}
}

func TestContextCacheAndInvalidation(t *testing.T) {
	gen := t.TempDir()
	src := protocol.SourceDesktop
	cid := "11111111-2222-3333-4444-555555555555"
	dir := filepath.Join(gen, src.DirName(), "brain", cid, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "transcript.jsonl")
	line1 := `{"step_index":0,"type":"USER_INPUT","status":"DONE","created_at":"2026-12-08T10:00:00Z","content":"hi"}`
	line2 := `{"step_index":1,"type":"PLANNER_RESPONSE","status":"DONE","created_at":"2026-12-08T10:00:01Z","input_tokens":1000,"cache_read_tokens":0,"output_tokens":50}`
	if err := os.WriteFile(path, []byte(line1+"\n"+line2+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	fixed := time.Unix(1_800_000_000, 0)
	m := New(gen, "agy.exe")
	m.SetClock(func() time.Time { return fixed })

	snap, resolved, err := m.Context(src, cid)
	if err != nil {
		t.Fatalf("Context: %v", err)
	}
	if resolved != cid {
		t.Fatalf("resolved = %s", resolved)
	}
	if snap.Turns != 1 || snap.UserMessages != 1 || snap.Warmup != true {
		t.Fatalf("first snapshot wrong: %+v", snap)
	}

	// Same mtime+size must come from the cache; the freshness clock still moves.
	fixed = fixed.Add(5 * time.Second)
	snap2, _, err := m.Context(src, cid)
	if err != nil {
		t.Fatal(err)
	}
	if snap2.ServerNowMs != fixed.UnixMilli() {
		t.Fatalf("ServerNowMs not refreshed: %d", snap2.ServerNowMs)
	}
	if snap2.Turns != 1 {
		t.Fatalf("cache returned a different snapshot: %+v", snap2)
	}

	// Appending a line changes size, so the snapshot must be recomputed.
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	line3 := `{"step_index":2,"type":"PLANNER_RESPONSE","status":"DONE","created_at":"2026-12-08T10:00:02Z","input_tokens":200,"cache_read_tokens":900,"output_tokens":70}`
	if _, err := f.WriteString(line3 + "\n"); err != nil {
		t.Fatal(err)
	}
	f.Close()
	snap3, _, err := m.Context(src, cid)
	if err != nil {
		t.Fatal(err)
	}
	if snap3.Turns != 2 {
		t.Fatalf("append was not picked up: %+v", snap3)
	}
	if snap3.Limit != metrics.LimitDefault {
		t.Fatalf("limit = %d", snap3.Limit)
	}
}

func TestLatestCIDFallsBackToNewest(t *testing.T) {
	gen := t.TempDir()
	src := protocol.SourceDesktop
	oldCID := "aaaaaaaa-1111-2222-3333-444444444444"
	newCID := "bbbbbbbb-1111-2222-3333-444444444444"
	for i, cid := range []string{oldCID, newCID} {
		dir := filepath.Join(gen, src.DirName(), "brain", cid, ".system_generated", "logs")
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(dir, "transcript.jsonl")
		if err := os.WriteFile(path, []byte(`{"type":"USER_INPUT","created_at":"2026-12-08T10:00:00Z"}`+"\n"), 0o644); err != nil {
			t.Fatal(err)
		}
		stamp := time.Now().Add(time.Duration(i) * time.Hour)
		if err := os.Chtimes(path, stamp, stamp); err != nil {
			t.Fatal(err)
		}
	}
	m := New(gen, "agy.exe")
	got, err := m.LatestCID(src)
	if err != nil {
		t.Fatal(err)
	}
	if got != newCID {
		t.Fatalf("newest cid = %s, want %s", got, newCID)
	}
	// A genDir with no sessions yields ErrNoSession. DirName() is now fixed to
	// "antigravity" for every Source value, so an empty root is the only way to
	// reach that branch.
	if _, err := New(t.TempDir(), "agy.exe").LatestCID(protocol.SourceDesktop); !errors.Is(err, ErrNoSession) {
		t.Fatalf("empty genDir: got %v, want ErrNoSession", err)
	}
}

// TestAgainstRealTranscript reads the machine's newest transcript (read-only)
// and checks the monitor returns exactly what the metrics package computes.
func TestAgainstRealTranscript(t *testing.T) {
	gen := defaultGenDir(t)
	var src protocol.Source
	var cid string
	for _, candidate := range []protocol.Source{protocol.SourceDesktop} {
		m := New(gen, "agy.exe")
		got, err := m.LatestCID(candidate)
		if err == nil && got != "" {
			src, cid = candidate, got
			break
		}
	}
	if cid == "" {
		t.Skip("这台机器上没有可读的 transcript.jsonl，跳过真实数据对齐")
	}

	fixed := time.Now()
	m := New(gen, "agy.exe")
	m.SetClock(func() time.Time { return fixed })
	snap, resolved, err := m.Context(src, cid)
	if err != nil {
		t.Fatalf("Context(%s/%s): %v", src, cid, err)
	}
	if resolved != cid {
		t.Fatalf("resolved %s", resolved)
	}

	path := m.TranscriptPath(src, cid)
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	recs, err := metrics.Parse(bufio.NewScanner(f))
	if err != nil {
		t.Fatal(err)
	}
	want := metrics.Compute(recs, fixed)
	if snap.Turns != want.Turns || snap.UserMessages != want.UserMessages ||
		snap.TotalCacheRead != want.TotalCacheRead || snap.LastCtx != want.LastCtx ||
		snap.SessionHitRate != want.SessionHitRate || snap.Limit != want.Limit {
		t.Fatalf("monitor snapshot diverges from metrics:\n got %+v\nwant %+v", snap, want)
	}
	if !reflect.DeepEqual(snap.Recent, want.Recent) {
		t.Fatalf("recent window diverges:\n got %+v\nwant %+v", snap.Recent, want.Recent)
	}
	t.Logf("real transcript %s/%s: turns=%d ctx=%d hit=%.2f%% limit=%d",
		src, cid, snap.Turns, snap.LastCtx, snap.SessionHitRate, snap.Limit)
}

func TestSwarmDetectionIsQuiet(t *testing.T) {
	gen := t.TempDir()
	src := protocol.SourceDesktop
	cid := "cccccccc-1111-2222-3333-444444444444"
	m := New(gen, "agy.exe")
	if active, members := m.swarm(src, cid); active || len(members) != 0 {
		t.Fatalf("no swarm dir must be quiet: %v %v", active, members)
	}
	dir := filepath.Join(gen, src.DirName(), "brain", cid, ".system_generated")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	manifest := `{"active":true,"members":[{"name":"parser","role":"worker","status":"running"},{"name":"boss","role":"coordinator","status":"running"}]}`
	if err := os.WriteFile(filepath.Join(dir, "swarm.json"), []byte(manifest), 0o644); err != nil {
		t.Fatal(err)
	}
	active, members := m.swarm(src, cid)
	if !active || len(members) != 1 || members[0] != "parser" {
		t.Fatalf("swarm parse: %v %v", active, members)
	}
}

func defaultGenDir(t *testing.T) string {
	t.Helper()
	home, err := os.UserHomeDir()
	if err != nil {
		t.Skip("no home dir")
	}
	gen := filepath.Join(home, ".gemini")
	if _, err := os.Stat(gen); err != nil {
		t.Skip("no .gemini on this machine")
	}
	return gen
}
