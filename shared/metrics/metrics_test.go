package metrics

import (
	"bufio"
	"fmt"
	"strings"
	"testing"
	"time"
)

func scan(t *testing.T, lines []string) []Record {
	t.Helper()
	r := bufio.NewScanner(strings.NewReader(strings.Join(lines, "\n")))
	recs, err := Parse(r)
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	return recs
}

func TestWarmupFirstTurn(t *testing.T) {
	recs := scan(t, []string{
		`{"step_index":0,"type":"USER_INPUT","created_at":"2026-11-14T16:00:00Z","content":"hi"}`,
		`{"step_index":1,"type":"PLANNER_RESPONSE","created_at":"2026-11-14T16:00:01Z","input_tokens":19036,"cache_read_tokens":0,"output_tokens":549}`,
	})
	st := Compute(recs, time.UnixMilli(1700000000000))
	if !st.Warmup {
		t.Fatalf("first turn with zero cache read must be a warmup")
	}
	if st.LastHitRate != 0 {
		t.Fatalf("warmup hit rate = %v, want 0", st.LastHitRate)
	}
	if st.UserMessages != 1 || st.Turns != 1 {
		t.Fatalf("counts = users %d turns %d", st.UserMessages, st.Turns)
	}
}

func TestNotWarmupAfterSecondTurn(t *testing.T) {
	recs := scan(t, []string{
		`{"type":"USER_INPUT","created_at":"2026-11-14T16:00:00Z"}`,
		`{"step_index":1,"type":"PLANNER_RESPONSE","created_at":"2026-11-14T16:00:01Z","input_tokens":100,"cache_read_tokens":0,"output_tokens":10}`,
		`{"step_index":2,"type":"PLANNER_RESPONSE","created_at":"2026-11-14T16:00:02Z","input_tokens":50,"cache_read_tokens":150,"output_tokens":20}`,
	})
	st := Compute(recs, time.UnixMilli(1))
	if st.Warmup {
		t.Fatalf("two turns is never a warmup")
	}
	if st.LastCtx != 200 {
		t.Fatalf("ctx = %d, want 200", st.LastCtx)
	}
	if st.LastHitRate != 75 {
		t.Fatalf("hit rate = %v, want 75", st.LastHitRate)
	}
	// session = 150 / (150 + 150) * 100
	if st.SessionHitRate != 50 {
		t.Fatalf("session hit rate = %v, want 50", st.SessionHitRate)
	}
}

func TestSkipZeroTokenRows(t *testing.T) {
	recs := scan(t, []string{
		`{"step_index":1,"type":"PLANNER_RESPONSE","input_tokens":0,"cache_read_tokens":0,"output_tokens":0}`,
	})
	st := Compute(recs, time.UnixMilli(1))
	if st.Turns != 0 {
		t.Fatalf("all-zero row counted as a turn")
	}
}

func TestLimitSwitchesAt512K(t *testing.T) {
	// 511,999 stays on the 512K reference line.
	small := scan(t, []string{
		`{"step_index":1,"type":"PLANNER_RESPONSE","input_tokens":511999,"cache_read_tokens":0,"output_tokens":1}`,
	})
	if got := Compute(small, time.UnixMilli(1)).Limit; got != LimitDefault {
		t.Fatalf("limit below the line = %d, want %d", got, LimitDefault)
	}
	// 512,001 switches the scale to 1M.
	big := scan(t, []string{
		`{"step_index":1,"type":"PLANNER_RESPONSE","input_tokens":512001,"cache_read_tokens":0,"output_tokens":1}`,
	})
	if got := Compute(big, time.UnixMilli(1)).Limit; got != LimitExpanded {
		t.Fatalf("limit above the line = %d, want %d", got, LimitExpanded)
	}
}

func TestSharesNeverExceedUsage(t *testing.T) {
	recs := scan(t, []string{
		`{"step_index":1,"type":"PLANNER_RESPONSE","input_tokens":1000,"cache_read_tokens":7000,"output_tokens":10}`,
	})
	st := Compute(recs, time.UnixMilli(1))
	if st.UsagePct <= 0 || st.UsagePct > 100 {
		t.Fatalf("usage pct out of range: %v", st.UsagePct)
	}
	if st.CacheSharePct+st.InputSharePct > st.UsagePct+1e-9 {
		t.Fatalf("shares %v + %v exceed usage %v", st.CacheSharePct, st.InputSharePct, st.UsagePct)
	}
}

func TestRecentWindowKeepsNewestTen(t *testing.T) {
	var lines []string
	for i := 1; i <= 25; i++ {
		lines = append(lines, fmt.Sprintf(
			`{"step_index":%d,"type":"PLANNER_RESPONSE","created_at":"2026-11-14T16:00:%02dZ","input_tokens":100,"cache_read_tokens":900,"output_tokens":5}`, i, i%60))
	}
	st := Compute(scan(t, lines), time.UnixMilli(1))
	if len(st.Recent) != RecentTurns {
		t.Fatalf("recent len = %d, want %d", len(st.Recent), RecentTurns)
	}
	if st.Recent[0].Step != 16 || st.Recent[len(st.Recent)-1].Step != 25 {
		t.Fatalf("recent window = %d..%d, want 16..25", st.Recent[0].Step, st.Recent[len(st.Recent)-1].Step)
	}
	if st.Turns != 25 {
		t.Fatalf("turns = %d, want 25", st.Turns)
	}
}

func TestCompactionsAndUserInputs(t *testing.T) {
	recs := scan(t, []string{
		`{"type":"USER_INPUT","created_at":"2026-11-14T16:00:00Z"}`,
		`{"type":"USER_INPUT","created_at":"2026-11-14T16:00:01Z"}`,
		`{"type":"CHECKPOINT","created_at":"2026-11-14T16:00:02Z"}`,
	})
	st := Compute(recs, time.UnixMilli(1))
	if st.UserMessages != 2 || st.Compactions != 1 {
		t.Fatalf("users %d compactions %d", st.UserMessages, st.Compactions)
	}
}

func TestMalformedLinesAreSkipped(t *testing.T) {
	recs := scan(t, []string{
		`{"type":"USER_INPUT"}`,
		`{"type":"PLANNER_RESPONSE","input_tokens":10,`,
		`{"type":"CHECKPOINT"}`,
	})
	if len(recs) != 2 {
		t.Fatalf("kept %d records, want 2", len(recs))
	}
}

func TestNewestCID(t *testing.T) {
	base := time.UnixMilli(1000)
	got := Newest([]CIDStamp{
		{CID: "a", Modified: base},
		{CID: "b", Modified: base.Add(time.Minute)},
		{CID: "c", Modified: base.Add(-time.Minute)},
	})
	if got != "b" {
		t.Fatalf("newest = %q, want b", got)
	}
	if Newest(nil) != "" {
		t.Fatalf("empty list must return empty cid")
	}
}
