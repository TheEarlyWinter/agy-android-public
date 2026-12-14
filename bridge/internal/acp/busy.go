package acp

// Read-only "is the desktop app working on this session?" judgement (phase 10,
// step 10.5.2, plan 2A).
//
// The bridge used to guess from a transcript mtime younger than 3 seconds. A
// long thought or a 54-second background command writes nothing for tens of
// seconds, so the phone's prompt slipped through to a second `agy acp` worker
// and the two runs split the session (duplicate step_index, phantom replies,
// approval cards the desktop never saw). This file replaces that blind window
// with a structural read of the transcript's own tail: the last records say
// whether a step is still RUNNING or a tool call has not come back yet, and the
// 15-second write window is only the last-resort hint.
//
// The only input is the tail of transcript.jsonl (at most 64 KiB) plus the
// file's mtime. No private RPC, no database, no credentials: one stat and one
// short read, microsecond-scale.

import (
	"encoding/json"
	"io"
	"os"
	"strings"
	"time"

	"agy-android/shared/protocol"
)

// BusyReason values are wire strings (ServerFrame.Reason): the phone shows
// them verbatim in its "the computer is busy" strip.
const (
	// BusyReasonRunningStep: a step is still RUNNING in the transcript tail.
	BusyReasonRunningStep = "desktop_running_step"
	// BusyReasonPendingTool: the last real record asked for a tool and no
	// result has come back yet.
	BusyReasonPendingTool = "desktop_pending_tool"
	// BusyReasonRecentWrite: the transcript moved within the last 15s and the
	// write is not the bridge's own.
	BusyReasonRecentWrite = "desktop_recent_write"
)

const (
	// BusyTailLimit is how many trailing bytes InspectTranscriptBusy is fed.
	// 64 KiB holds dozens of records: enough to see a RUNNING step and the
	// record that closes it, small enough to read in one go.
	BusyTailLimit = 64 << 10
	// BusyWriteWindow is how long a non-bridge write counts as "still
	// working". It replaces the old 3s window, which missed long thoughts.
	BusyWriteWindow = 15 * time.Second
)

// BusyVerdict is the answer of InspectTranscriptBusy: Busy false always means
// "no evidence the desktop app is mid-work", true always carries a wire reason.
type BusyVerdict struct {
	Busy   bool
	Reason string
}

// String renders the verdict for logs and test failures ("idle" or the reason).
func (v BusyVerdict) String() string {
	if !v.Busy {
		return "idle"
	}
	return v.Reason
}

// transcriptRecord is the subset of a transcript.jsonl line this judgement
// needs. StepIndex is a pointer so "no step_index at all" stays distinguishable
// from step 0.
type transcriptRecord struct {
	Type      string            `json:"type"`
	Source    string            `json:"source"`
	Status    string            `json:"status"`
	StepIndex *int              `json:"step_index"`
	CreatedAt string            `json:"created_at"`
	ToolCalls []json.RawMessage `json:"tool_calls"`
}

// unfinishedStepStartedMs estimates when the still-open work in a
// transcript tail began: the RUNNING step's own created_at when there is
// one, else the newest non-system record's, else the caller's fallback
// (the file mtime). Used only for the activity list's StartedMs.
func unfinishedStepStartedMs(tailBytes []byte, fallbackMs int64) int64 {
	recs := parseTranscriptTail(tailBytes)
	for i, rec := range recs {
		if !strings.EqualFold(rec.Status, "RUNNING") || rec.StepIndex == nil {
			continue
		}
		if !stepClosed(recs[i+1:], *rec.StepIndex) {
			if ms := parseTranscriptTime(rec.CreatedAt); ms > 0 {
				return ms
			}
			break
		}
	}
	if last := lastNonSystemRecord(recs); last != nil {
		if ms := parseTranscriptTime(last.CreatedAt); ms > 0 {
			return ms
		}
	}
	return fallbackMs
}

// terminalStatuses are the statuses that close a step. Anything else (RUNNING,
// INVALID) leaves it open.
var terminalStatuses = map[string]bool{
	"DONE":      true,
	"CANCELED":  true,
	"CANCELLED": true,
	"ERROR":     true,
}

// InspectTranscriptBusy judges the desktop side from the transcript tail.
//
// Order, as the plan fixes it:
//
//  1. ownSigMatches (or a bridge turn of its own) => not external busy;
//  2. a step still RUNNING in the tail, not closed afterwards =>
//     desktop_running_step;
//  3. the last non-system record is a PLANNER_RESPONSE carrying tool_calls
//     with no result after it => desktop_pending_tool;
//  4. the file moved inside BusyWriteWindow and that write is not ours =>
//     desktop_recent_write;
//  5. otherwise idle.
//
// Closing a step: a later record with the same step_index in a terminal status
// settles it. The real transcript also signals completion one step further —
// the tool result of step N is written as step N+1 with status DONE — so a
// terminal record at a *higher* step_index settles the step as well. Without
// that second half, every old RUNNING record left inside the 64 KiB window
// would read as "busy forever" on a perfectly idle session (they are ordinary
// history: a background command that finished minutes ago).
func InspectTranscriptBusy(tailBytes []byte, mtime time.Time, now time.Time, ownSigMatches bool) BusyVerdict {
	if ownSigMatches {
		return BusyVerdict{}
	}
	recs := parseTranscriptTail(tailBytes)

	// 2. A step that is still RUNNING and has not been closed.
	for i, rec := range recs {
		if !strings.EqualFold(rec.Status, "RUNNING") || rec.StepIndex == nil {
			continue
		}
		if !stepClosed(recs[i+1:], *rec.StepIndex) {
			return BusyVerdict{Busy: true, Reason: BusyReasonRunningStep}
		}
	}

	// 3. A planner record that asked for a tool nobody has run yet.
	if last := lastNonSystemRecord(recs); last != nil {
		if strings.EqualFold(last.Type, "PLANNER_RESPONSE") && hasToolCalls(last) {
			return BusyVerdict{Busy: true, Reason: BusyReasonPendingTool}
		}
	}

	// 4. A recent write that is not the bridge's own.
	if !mtime.IsZero() && now.Sub(mtime) <= BusyWriteWindow {
		return BusyVerdict{Busy: true, Reason: BusyReasonRecentWrite}
	}

	return BusyVerdict{}
}

// stepClosed reports whether the records after a RUNNING step settle it: the
// same step_index reaching a terminal status, or the run having moved on to a
// later step that already finished. Bookkeeping rows are skipped: a
// SYSTEM_MESSAGE stamped "DONE" while a tool is still running closes nothing.
//
// Closure rule, as settled in review: a NON-SYSTEM record in a terminal status
// (DONE / CANCELED / ERROR) at the SAME step_index or at any HIGHER step_index
// counts as closed. Both halves are needed: the host writes a tool's result as
// the next step_index with status DONE, so requiring the same index alone would
// leave every finished background command reading as "busy forever".
func stepClosed(rest []transcriptRecord, step int) bool {
	for _, rec := range rest {
		if !terminalStatuses[strings.ToUpper(rec.Status)] || isSystemRecord(rec) {
			continue
		}
		if rec.StepIndex == nil {
			continue
		}
		if *rec.StepIndex == step || *rec.StepIndex > step {
			return true
		}
	}
	return false
}

// lastNonSystemRecord is the newest record that is not bookkeeping. The host
// interleaves SYSTEM_MESSAGE rows (reminders, timestamps) that say nothing
// about whether work is outstanding.
func lastNonSystemRecord(recs []transcriptRecord) *transcriptRecord {
	for i := len(recs) - 1; i >= 0; i-- {
		if isSystemRecord(recs[i]) {
			continue
		}
		return &recs[i]
	}
	return nil
}

func isSystemRecord(rec transcriptRecord) bool {
	if strings.EqualFold(rec.Source, "SYSTEM") {
		return true
	}
	return strings.HasPrefix(strings.ToUpper(rec.Type), "SYSTEM_")
}

// hasToolCalls reports whether a planner record asked for at least one tool.
// An empty (or absent) array is the "I am done, here is the answer" shape and
// must not count.
func hasToolCalls(rec *transcriptRecord) bool {
	for _, raw := range rec.ToolCalls {
		if len(strings.TrimSpace(string(raw))) > len("{}") {
			return true
		}
	}
	return false
}

// parseTranscriptTail turns the tail bytes into records, tolerating a first
// line cut in half by the 64 KiB read and a last line the host is still
// appending. Unparseable lines are skipped, never fatal.
func parseTranscriptTail(tailBytes []byte) []transcriptRecord {
	if len(tailBytes) == 0 {
		return nil
	}
	lines := strings.Split(string(tailBytes), "\n")
	// A tail read from the middle of the file starts inside a record: drop
	// that fragment. A tail read from offset 0 starts with '{'.
	if len(lines) > 0 && !strings.HasPrefix(strings.TrimSpace(lines[0]), "{") {
		lines = lines[1:]
	}
	out := make([]transcriptRecord, 0, len(lines))
	for _, line := range lines {
		line = strings.TrimSpace(line)
		if line == "" || !strings.HasPrefix(line, "{") {
			continue
		}
		var rec transcriptRecord
		if err := json.Unmarshal([]byte(line), &rec); err != nil {
			continue // half-written line
		}
		if rec.Type == "" {
			continue
		}
		out = append(out, rec)
	}
	return out
}

// ReadTranscriptTail reads at most BusyTailLimit trailing bytes of path and
// returns them with the file's mtime. It never reads the whole transcript, so
// a session with a megabyte of history costs the same as a fresh one.
func ReadTranscriptTail(path string) (tail []byte, mtime time.Time, err error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, time.Time{}, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, time.Time{}, err
	}
	size := st.Size()
	start := size - BusyTailLimit
	if start < 0 {
		start = 0
	}
	buf := make([]byte, size-start)
	if len(buf) > 0 {
		if _, rerr := f.ReadAt(buf, start); rerr != nil && rerr != io.EOF {
			return nil, time.Time{}, rerr
		}
	}
	return buf, st.ModTime(), nil
}

// DesktopBusy judges whether the desktop app is working on this session, from
// the read-only tail of its transcript. A missing or unreadable transcript is
// "not busy": there is nothing to collide with.
//
// A turn of the bridge's own (audit A08 registry) or a disk signature equal to
// the bridge's last write is never external activity, so the caller gets a
// plain idle verdict and the normal send path runs.
func (m *Manager) DesktopBusy(src protocol.Source, cid string) BusyVerdict {
	tail, mtime, err := ReadTranscriptTail(m.transcriptPath(src, cid))
	if err != nil {
		return BusyVerdict{}
	}
	own := false
	if s := m.lookupSession(src, cid); s != nil {
		if s.busy.Load() {
			own = true
		} else if sig, serr := m.currentSig(src, cid); serr == nil {
			if bs := s.bridgeSigSnapshot(); bs.valid && bs == sig {
				own = true
			}
		}
	}
	return InspectTranscriptBusy(tail, mtime, time.Now(), own)
}
