package acp

// Read-only aggregates behind GET /api/v1/activity (phase 10, step 10.1):
// every pending card of every source, and every turn that is running right
// now. Both are pure reads of state the manager already keeps — the pending map
// (live cards plus the ones restored from state/pending.json) and the audit-A08
// turn registry — so the phone's "today" inbox costs one HTTP round trip and
// never opens a session.

import (
	"os"
	"path/filepath"
	"sort"
	"time"

	"agy-android/shared/protocol"
)

// AllPending flattens the outstanding cards of every source into the phone's
// inbox shape. Orphans are dropped for the same reason Pending drops them: a
// card restored from disk after a bridge restart has no live ACP request behind
// it, so it can never be answered and must not sit in the inbox forever.
//
// Both returned slices are non-nil: an empty inbox is [] on the wire, never
// null. Order is oldest-first (CreatedAt, then id) so the phone's list is stable
// across polls instead of following Go's map iteration.
func (m *Manager) AllPending() ([]protocol.PendingPermissionItem, []protocol.PendingQuestionItem) {
	m.mu.Lock()
	items := make([]*pendingItem, 0, len(m.pending))
	for _, it := range m.pending {
		items = append(items, it)
	}
	m.mu.Unlock()

	sort.Slice(items, func(i, j int) bool {
		if items[i].CreatedAt.Equal(items[j].CreatedAt) {
			return items[i].ID < items[j].ID
		}
		return items[i].CreatedAt.Before(items[j].CreatedAt)
	})

	perms := []protocol.PendingPermissionItem{}
	questions := []protocol.PendingQuestionItem{}
	for _, it := range items {
		if it.Orphan {
			continue
		}
		title := m.sessionTitle(it.Source, it.CID)
		if it.Kind == "question" {
			questions = append(questions, protocol.PendingQuestionItem{
				Source: it.Source, CID: it.CID, SessionTitle: title, Question: it.Q,
			})
			continue
		}
		perms = append(perms, protocol.PendingPermissionItem{
			Source: it.Source, CID: it.CID, SessionTitle: title, Request: it.Perm,
		})
	}
	return perms, questions
}

// runningScanWindow bounds how far back the disk scan in RunningSessions
// looks for a desktop session that might still be working, and
// runningScanLimit bounds the candidate transcripts inspected (and thus the
// IO one activity poll can cause).
const (
	runningScanWindow = 30 * time.Minute
	runningScanLimit  = 30
)

// RunningSessions lists the sessions with a live turn on the bridge. A session
// whose turns were all cancelled is idle even though its registration has not
// been reaped yet, so the list matches what busy reports.
//
// v1.4.1 (fix 7.1): bridge turns are not the whole truth — the desktop app
// may be mid-task on a session this bridge never opened (or after a bridge
// restart). Candidates beyond the turn registry (known sessions, sessions
// with a pending card, and recently-written transcripts on disk, capped)
// are therefore also judged from their transcript tail: only a strong
// structural signal counts (a step still RUNNING, or a tool call whose
// result never came back). A merely recent write does NOT count, so a
// just-finished reply never lingers as "running" for the write window.
//
// The result is non-nil ([] on the wire) and ordered by start time, oldest
// first, so the phone shows the longest-running task at the top.
func (m *Manager) RunningSessions() []protocol.RunningSessionItem {
	m.mu.Lock()
	sess := make([]*sessionState, 0, len(m.sess))
	for _, s := range m.sess {
		sess = append(sess, s)
	}
	m.mu.Unlock()

	out := make([]protocol.RunningSessionItem, 0, len(sess))
	seen := make(map[string]bool, len(sess))
	for _, s := range sess {
		started, ok := s.runningSince()
		if !ok {
			continue
		}
		seen[string(s.source)+"|"+s.cid] = true
		out = append(out, protocol.RunningSessionItem{
			Source: s.source, CID: s.cid, Title: s.titleSnapshot(),
			StartedMs: started.UnixMilli(),
		})
	}

	for _, cand := range m.runningCandidates(sess) {
		key := string(cand.Source) + "|" + cand.CID
		if seen[key] {
			continue
		}
		seen[key] = true
		tail, mtime, err := ReadTranscriptTail(m.transcriptPath(cand.Source, cand.CID))
		if err != nil {
			continue
		}
		verdict := InspectTranscriptBusy(tail, mtime, time.Now(), m.ownTranscriptWrite(cand.Source, cand.CID))
		if !verdict.Busy {
			continue
		}
		if verdict.Reason != BusyReasonRunningStep && verdict.Reason != BusyReasonPendingTool {
			continue // recent writes alone never read as "running"
		}
		out = append(out, protocol.RunningSessionItem{
			Source: cand.Source, CID: cand.CID, Title: m.sessionTitle(cand.Source, cand.CID),
			StartedMs: unfinishedStepStartedMs(tail, mtime.UnixMilli()),
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].StartedMs == out[j].StartedMs {
			if out[i].Source == out[j].Source {
				return out[i].CID < out[j].CID
			}
			return out[i].Source < out[j].Source
		}
		return out[i].StartedMs < out[j].StartedMs
	})
	return out
}

type runningCandidate struct {
	Source protocol.Source
	CID    string
	mtime  time.Time
}

// runningCandidates collects the sessions worth a transcript-tail check:
// every session the bridge knows (a pending card's session is among them —
// its unanswered tool call is exactly the pending-tool tail shape), plus
// the most recently written transcripts under the brain directory (the
// desktop-only sessions). The disk side is bounded twice — a 30-minute
// recency window and a 30-candidate cap — so one activity poll stays cheap.
func (m *Manager) runningCandidates(sess []*sessionState) []runningCandidate {
	byKey := make(map[string]runningCandidate)
	add := func(src protocol.Source, cid string, mtime time.Time) {
		if !src.Valid() || !isUUID(cid) {
			return
		}
		key := string(src) + "|" + cid
		if cur, ok := byKey[key]; !ok || mtime.After(cur.mtime) {
			byKey[key] = runningCandidate{Source: src, CID: cid, mtime: mtime}
		}
	}
	for _, s := range sess {
		add(s.source, s.cid, time.Time{})
	}
	if m.opts.GenDir != "" {
		brainRoot := filepath.Join(m.opts.GenDir, protocol.SourceDesktop.DirName(), "brain")
		if entries, err := os.ReadDir(brainRoot); err == nil {
			cutoff := time.Now().Add(-runningScanWindow)
			for _, e := range entries {
				if !e.IsDir() || !isUUID(e.Name()) {
					continue
				}
				mtime := m.transcriptMtime(protocol.SourceDesktop, e.Name())
				if mtime.IsZero() || mtime.Before(cutoff) {
					continue
				}
				add(protocol.SourceDesktop, e.Name(), mtime)
			}
		}
	}
	out := make([]runningCandidate, 0, len(byKey))
	for _, c := range byKey {
		out = append(out, c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].mtime.After(out[j].mtime) })
	if len(out) > runningScanLimit {
		out = out[:runningScanLimit]
	}
	return out
}

// transcriptMtime is the newest mtime of a session's two transcript files,
// zero when neither exists.
func (m *Manager) transcriptMtime(src protocol.Source, cid string) time.Time {
	var newest time.Time
	for _, path := range []string{m.fullTranscriptPath(src, cid), m.transcriptPath(src, cid)} {
		if st, err := os.Stat(path); err == nil && st.ModTime().After(newest) {
			newest = st.ModTime()
		}
	}
	return newest
}

// ownTranscriptWrite mirrors DesktopBusy's own-write test: the bridge's
// signature on disk (or its live turn) means the tail is its own doing.
func (m *Manager) ownTranscriptWrite(src protocol.Source, cid string) bool {
	s := m.lookupSession(src, cid)
	if s == nil {
		return false
	}
	if s.busy.Load() {
		return true
	}
	if sig, err := m.currentSig(src, cid); err == nil {
		if bs := s.bridgeSigSnapshot(); bs.valid && bs == sig {
			return true
		}
	}
	return false
}

// sessionTitle is the title the bridge learned for a session, empty when it
// never did. It deliberately does not invent "Session <cid8>": the inbox shows
// a title only when the host knows the real one.
func (m *Manager) sessionTitle(src protocol.Source, cid string) string {
	if s := m.lookupSession(src, cid); s != nil {
		return s.titleSnapshot()
	}
	return ""
}
