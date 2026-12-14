// Package metrics turns an Antigravity transcript.jsonl into the context and
// cache numbers the phone shows. It is pure: no filesystem, no clock unless a
// caller passes one in, so the bridge can cache snapshots by (mtime, size).
package metrics

import (
	"bufio"
	"encoding/json"
	"math"
	"sort"
	"strings"
	"time"

	"agy-android/shared/protocol"
)

// LimitDefault is the 512K compaction reference line of the Gemini window.
const LimitDefault = 512_000

// LimitExpanded is the 1M ceiling used once a session grows past LimitDefault.
const LimitExpanded = 1_000_000

// RecentTurns is how many turns the sparkline keeps.
const RecentTurns = 10

// Record is the subset of a transcript.jsonl line this package reads.
type Record struct {
	StepIndex       int    `json:"step_index"`
	Source          string `json:"source"`
	Type            string `json:"type"`
	Status          string `json:"status"`
	CreatedAt       string `json:"created_at"`
	Content         string `json:"content"`
	Thinking        string `json:"thinking"`
	InputTokens     int    `json:"input_tokens"`
	CacheReadTokens int    `json:"cache_read_tokens"`
	OutputTokens    int    `json:"output_tokens"`
}

// Parse reads every line of a transcript. A malformed or truncated line is
// skipped rather than failing the whole snapshot: the file is appended to by
// the host while we read it.
func Parse(r *bufio.Scanner) ([]Record, error) {
	// Transcript lines can be a few hundred KB (long tool output); give the
	// scanner room beyond the 64KB default.
	r.Buffer(make([]byte, 0, 256*1024), 8*1024*1024)
	var out []Record
	for r.Scan() {
		line := strings.TrimSpace(r.Text())
		if line == "" {
			continue
		}
		var rec Record
		if err := json.Unmarshal([]byte(line), &rec); err != nil {
			continue // partial last line while the host is writing
		}
		if rec.Type == "" {
			continue
		}
		out = append(out, rec)
	}
	return out, r.Err()
}

// Compute builds the context snapshot from parsed records.
//
// Formulas, per the implementation plan:
//
//	ctx      = input_tokens + cache_read_tokens
//	hitRate  = round1(cache_read / ctx * 100)
//	session  = totalCacheRead / (totalInput + totalCacheRead) * 100
//	warmup   = turns == 1 && lastCacheRead == 0
//	limit    = 512000, or 1000000 once any turn's ctx exceeds 512000
func Compute(recs []Record, now time.Time) protocol.ContextStats {
	var a Accumulator
	a.AddAll(recs)
	return a.Snapshot(now)
}

// Accumulator folds records into a ContextStats incrementally: Add one
// record at a time (a transcript tail) and Snapshot when asked. Compute is
// the fold-everything shortcut over the same accumulator, so the two can
// never disagree.
type Accumulator struct {
	st            protocol.ContextStats
	turns         int
	lastCacheRead int
	lastAt        time.Time
	lastCreatedAt string
	seen          bool
}

// Add folds one record in.
func (a *Accumulator) Add(rec Record) {
	a.seen = true
	a.lastCreatedAt = rec.CreatedAt
	if a.st.Recent == nil {
		a.st.Recent = []protocol.TurnStat{}
	}
	switch rec.Type {
	case "USER_INPUT":
		a.st.UserMessages++
	case "CHECKPOINT":
		a.st.Compactions++
	case "PLANNER_RESPONSE":
		if rec.InputTokens == 0 && rec.CacheReadTokens == 0 && rec.OutputTokens == 0 {
			return // bookkeeping row, not a real turn
		}
		a.turns++
		ctx := rec.InputTokens + rec.CacheReadTokens
		a.st.TotalInput += rec.InputTokens
		a.st.TotalCacheRead += rec.CacheReadTokens
		a.st.TotalOutput += rec.OutputTokens
		a.st.LastCtx = ctx
		a.st.LastHitRate = hitRate(rec.CacheReadTokens, ctx)
		a.lastCacheRead = rec.CacheReadTokens
		at := parseTime(rec.CreatedAt)
		if at.After(a.lastAt) {
			a.lastAt = at
		}
		a.st.Recent = append(a.st.Recent, protocol.TurnStat{
			Step:     rec.StepIndex,
			Ctx:      ctx,
			InTok:    rec.InputTokens,
			CacheTok: rec.CacheReadTokens,
			OutTok:   rec.OutputTokens,
			HitRate:  a.st.LastHitRate,
			AtMs:     at.UnixMilli(),
		})
		if len(a.st.Recent) > RecentTurns {
			a.st.Recent = a.st.Recent[len(a.st.Recent)-RecentTurns:]
		}
	}
}

// AddAll folds a slice in order.
func (a *Accumulator) AddAll(recs []Record) {
	for _, rec := range recs {
		a.Add(rec)
	}
}

// Snapshot derives the ContextStats at now from everything folded so far.
func (a *Accumulator) Snapshot(now time.Time) protocol.ContextStats {
	st := a.st
	st.ServerNowMs = now.UnixMilli()
	if st.Recent == nil {
		st.Recent = []protocol.TurnStat{}
	} else {
		st.Recent = append([]protocol.TurnStat(nil), st.Recent...)
	}
	st.Turns = a.turns
	if total := st.TotalInput + st.TotalCacheRead; total > 0 {
		st.SessionHitRate = round2(float64(st.TotalCacheRead) / float64(total) * 100)
	}
	st.Warmup = a.turns == 1 && a.lastCacheRead == 0

	st.Limit = LimitDefault
	for _, t := range st.Recent {
		if t.Ctx > LimitDefault {
			st.Limit = LimitExpanded
			break
		}
	}
	if st.LastCtx > LimitDefault {
		st.Limit = LimitExpanded
	}

	st.UsagePct = math.Min(100, float64(st.LastCtx)/float64(st.Limit)*100)
	st.CacheSharePct = math.Min(st.UsagePct, float64(a.lastCacheRead)/float64(st.Limit)*100)
	st.InputSharePct = math.Max(0, st.UsagePct-st.CacheSharePct)

	if !a.lastAt.IsZero() {
		st.LastActiveMs = a.lastAt.UnixMilli()
	} else if a.seen {
		st.LastActiveMs = parseTime(a.lastCreatedAt).UnixMilli()
	}
	return st
}

func hitRate(cacheTok, ctx int) float64 {
	if ctx <= 0 {
		return 0
	}
	return round2(float64(cacheTok) / float64(ctx) * 100)
}

func round1(v float64) float64 { return math.Round(v*10) / 10 }
func round2(v float64) float64 { return math.Round(v*100) / 100 }

func parseTime(s string) time.Time {
	if s == "" {
		return time.Time{}
	}
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339, "2006-01-02T15:04:05Z"} {
		if t, err := time.Parse(layout, s); err == nil {
			return t
		}
	}
	return time.Time{}
}

// SortedCIDsByRecency returns the brain subdirectory names ordered by the
// modification time of their transcript, newest first. Feeds the "no cid
// given" fallback of the monitor endpoints.
type CIDStamp struct {
	CID      string
	Modified time.Time
}

// Newest returns the most recently modified CID, or "".
func Newest(stamps []CIDStamp) string {
	sort.Slice(stamps, func(i, j int) bool { return stamps[i].Modified.After(stamps[j].Modified) })
	if len(stamps) == 0 {
		return ""
	}
	return stamps[0].CID
}
