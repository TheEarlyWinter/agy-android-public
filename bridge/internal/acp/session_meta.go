package acp

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"agy-android/shared/protocol"
)

// ---------------------------------------------------------------------------
// Phone-managed session metadata (v1.5.0, F5)
// ---------------------------------------------------------------------------
//
// Pin, rename (alias) and archive are presentation state that belongs to the
// conversation, not to the agent's own transcript, so it lives in the
// bridge's state directory next to catalog.json and pending.json:
//
//	<StateDir>/session_meta.json   {"<cid>": {"pinned":true,...}, ...}
//
// HARD RULE: this file is the ONLY thing archive touches. A session is
// archived by flipping a flag here; its brain/<cid> directory and transcript
// are never moved, renamed or removed, so "恢复" is always one PATCH away.

// SessionMeta is one conversation's phone-side metadata.
type SessionMeta struct {
	Pinned      bool   `json:"pinned,omitempty"`
	PinnedAtMs  int64  `json:"pinnedAtMs,omitempty"`
	CustomTitle string `json:"customTitle,omitempty"` // "" = show the host title
	Archived    bool   `json:"archived,omitempty"`
	UpdatedAtMs int64  `json:"updatedAtMs,omitempty"`
}

// isZero reports whether a record carries no decision at all — the state in
// which the row is dropped from the file instead of being stored.
func (m SessionMeta) isZero() bool {
	return !m.Pinned && m.CustomTitle == "" && !m.Archived
}

// maxCustomTitleRunes caps an alias so a pasted paragraph cannot push the
// session list around. Longer input is truncated, never rejected.
const maxCustomTitleRunes = 80

// SessionMetaPatch is the three-state PATCH body: a nil field means "leave it
// as it is", a non-nil field carries the new value. CustomTitle's empty string
// restores the host's own title. JSON null decodes to nil, i.e. "no change",
// which is what the phone sends because its encoder omits nulls.
type SessionMetaPatch struct {
	Pinned      *bool   `json:"pinned"`
	CustomTitle *string `json:"customTitle"`
	Archived    *bool   `json:"archived"`
}

// sessionMetaStore is the in-memory table plus its atomic file. Its own mutex
// keeps it independent of Manager.mu (the store is read on the list hot path).
type sessionMetaStore struct {
	path    string
	mu      sync.Mutex
	entries map[string]SessionMeta
}

func newSessionMetaStore(stateDir string) *sessionMetaStore {
	path := ""
	if stateDir != "" {
		path = filepath.Join(stateDir, "session_meta.json")
	}
	return &sessionMetaStore{path: path, entries: map[string]SessionMeta{}}
}

// load restores the table at startup. A missing or corrupt file is simply
// "nothing pinned yet": the next patch rewrites it, and no other state
// depends on it, so a truncated write can never break a session.
func (s *sessionMetaStore) load() {
	if s.path == "" {
		return
	}
	b, err := os.ReadFile(s.path)
	if err != nil {
		return
	}
	var raw map[string]SessionMeta
	if json.Unmarshal(b, &raw) != nil {
		return
	}
	clean := make(map[string]SessionMeta, len(raw))
	for cid, m := range raw {
		if cid == "" {
			continue
		}
		m.CustomTitle = sanitizeCustomTitle(m.CustomTitle)
		if m.Pinned {
			if m.PinnedAtMs <= 0 {
				m.PinnedAtMs = 1 // a pinned record from a hand-edited file
			}
		} else {
			m.PinnedAtMs = 0
		}
		if m.isZero() {
			continue
		}
		clean[cid] = m
	}
	s.mu.Lock()
	s.entries = clean
	s.mu.Unlock()
}

// get returns one session's metadata (zero value when unknown).
func (s *sessionMetaStore) get(cid string) SessionMeta {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.entries[cid]
}

// snapshot copies the table for a list merge.
func (s *sessionMetaStore) snapshot() map[string]SessionMeta {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make(map[string]SessionMeta, len(s.entries))
	for cid, m := range s.entries {
		out[cid] = m
	}
	return out
}

// patch applies the three-state patch and persists the result. The in-memory
// table only changes after the file write succeeded, so a failed write leaves
// the bridge and the file agreeing with each other.
func (s *sessionMetaStore) patch(cid string, p SessionMetaPatch, now time.Time) (SessionMeta, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	cur := s.entries[cid]
	next := cur
	if p.Pinned != nil {
		if *p.Pinned {
			if !next.Pinned {
				next.PinnedAtMs = now.UnixMilli()
				if next.PinnedAtMs <= 0 {
					next.PinnedAtMs = 1
				}
			}
			next.Pinned = true
		} else {
			next.Pinned = false
			next.PinnedAtMs = 0
		}
	}
	if p.CustomTitle != nil {
		next.CustomTitle = sanitizeCustomTitle(*p.CustomTitle)
	}
	if p.Archived != nil {
		next.Archived = *p.Archived
	}
	next.UpdatedAtMs = now.UnixMilli()

	table := make(map[string]SessionMeta, len(s.entries)+1)
	for k, v := range s.entries {
		table[k] = v
	}
	if next.isZero() {
		// Nothing left to remember: drop the row instead of storing a
		// record that only says "default".
		delete(table, cid)
		next = SessionMeta{}
	} else {
		table[cid] = next
	}
	if err := s.persist(table); err != nil {
		return cur, err
	}
	s.entries = table
	return next, nil
}

// persist writes the whole table atomically (tmp + rename), the same way
// catalog.json and pending.json are written.
func (s *sessionMetaStore) persist(table map[string]SessionMeta) error {
	if s.path == "" {
		return nil // no state dir: in-memory only (embedded/test managers)
	}
	b, err := json.MarshalIndent(table, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(s.path), 0o700); err != nil {
		return err
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, s.path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

// sanitizeCustomTitle trims the alias, flattens line breaks (a pasted
// multi-line block would break the one-line row) and truncates to
// maxCustomTitleRunes without splitting a UTF-8 sequence.
func sanitizeCustomTitle(raw string) string {
	title := strings.TrimSpace(raw)
	if title == "" {
		return ""
	}
	if strings.ContainsAny(title, "\r\n\t") {
		title = strings.NewReplacer("\r\n", " ", "\r", " ", "\n", " ", "\t", " ").Replace(title)
		title = strings.TrimSpace(title)
	}
	if utf8.RuneCountInString(title) <= maxCustomTitleRunes {
		return title
	}
	runes := []rune(title)
	return string(runes[:maxCustomTitleRunes])
}

// ---------------------------------------------------------------------------
// Manager side
// ---------------------------------------------------------------------------

// applySessionMeta merges the persisted metadata into a list and orders it:
// pinned sessions first (newest pin first), then everything else by
// UpdatedMs descending. Archived rows stay IN the list — the phone filters
// them behind its "已归档" segment, so the count and the restore path need no
// second round trip.
func (m *Manager) applySessionMeta(rows []protocol.SessionSummary) []protocol.SessionSummary {
	if len(rows) == 0 || m.meta == nil {
		return rows
	}
	meta := m.meta.snapshot()
	for i := range rows {
		one, ok := meta[rows[i].CID]
		if !ok {
			continue
		}
		rows[i].Pinned = one.Pinned
		rows[i].CustomTitle = one.CustomTitle
		rows[i].Archived = one.Archived
	}
	sort.SliceStable(rows, func(i, j int) bool {
		pi, pj := rows[i].Pinned, rows[j].Pinned
		if pi != pj {
			return pi
		}
		if pi {
			mi, mj := meta[rows[i].CID].PinnedAtMs, meta[rows[j].CID].PinnedAtMs
			if mi != mj {
				return mi > mj
			}
		}
		return rows[i].UpdatedMs > rows[j].UpdatedMs
	})
	return rows
}

// PatchSessionMeta applies a pin / rename / archive change from the phone and
// reports the resulting metadata. It never touches the session's files.
func (m *Manager) PatchSessionMeta(src protocol.Source, cid string, patch SessionMetaPatch) (SessionMeta, error) {
	return m.meta.patch(cid, patch, time.Now())
}
