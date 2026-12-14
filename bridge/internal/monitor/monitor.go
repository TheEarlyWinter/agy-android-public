// Package monitor reads a session's transcript.jsonl (read-only) and the
// official `agy usage --json` quota, and caches both.
//
// Nothing here writes to the Antigravity data directory, and nothing touches
// oauth_creds.json or any .db file: the transcript is plain JSONL and the quota
// comes from the official CLI.
package monitor

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"agy-android/shared/metrics"
	"agy-android/shared/protocol"
)

// cacheSize caps how many (source, cid) snapshots stay hot.
const cacheSize = 24

// quotaTTL is how long `agy usage --json` output is reused.
const quotaTTL = 60 * time.Second

// ErrNoSession means the source has no session with a transcript yet.
var ErrNoSession = errors.New("该数据源下还没有任何会话")

// Monitor answers context/quota/swarm queries.
type Monitor struct {
	genDir string
	exe    string

	mu    sync.Mutex
	cache map[string]*entry
	order []string

	quotaMu  sync.Mutex
	quota    *protocol.Quota
	quotaAt  time.Time
	quotaErr string

	now    func() time.Time
	runner func(ctx context.Context, name string, args ...string) ([]byte, error)
}

type entry struct {
	mtimeMs  int64
	size     int64
	snapshot protocol.ContextStats
	// offset is how many leading bytes records were parsed from (always
	// ends at a newline), headHash the SHA-256 of the first 512 bytes.
	// A growing file with the same head is tailed from offset instead of
	// re-reading the whole transcript on every poll; acc carries the
	// running fold so the tail folds only its own new records in.
	offset   int64
	headHash [32]byte
	acc      metrics.Accumulator
}

// New builds a monitor. exe is the agy binary used for `usage --json`.
func New(genDir, exe string) *Monitor {
	return &Monitor{
		genDir: genDir,
		exe:    exe,
		cache:  map[string]*entry{},
		now:    time.Now,
		runner: runCommand,
	}
}

// SetClock replaces the clock (tests).
func (m *Monitor) SetClock(now func() time.Time) {
	m.mu.Lock()
	m.now = now
	m.mu.Unlock()
}

// SetRunner replaces the quota command runner (tests).
func (m *Monitor) SetRunner(fn func(ctx context.Context, name string, args ...string) ([]byte, error)) {
	m.quotaMu.Lock()
	m.runner = fn
	m.quotaMu.Unlock()
}

// BrainDir is <genDir>/antigravity/brain.
func (m *Monitor) BrainDir(source protocol.Source) string {
	return filepath.Join(m.genDir, source.DirName(), "brain")
}

// TranscriptPath builds the path for a known session id.
func (m *Monitor) TranscriptPath(source protocol.Source, cid string) string {
	return filepath.Join(m.BrainDir(source), cid, ".system_generated", "logs", "transcript.jsonl")
}

// LatestCID picks the session whose transcript was modified last.
func (m *Monitor) LatestCID(source protocol.Source) (string, error) {
	root := m.BrainDir(source)
	ents, err := os.ReadDir(root)
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrNoSession, err)
	}
	var best string
	var bestTime time.Time
	for _, e := range ents {
		if !e.IsDir() {
			continue
		}
		name := e.Name()
		if len(name) != 36 { // cheap UUID-ish filter before touching disk
			continue
		}
		st, err := os.Stat(m.TranscriptPath(source, name))
		if err != nil {
			continue
		}
		if st.ModTime().After(bestTime) {
			bestTime = st.ModTime()
			best = name
		}
	}
	if best == "" {
		return "", ErrNoSession
	}
	return best, nil
}

// Context returns the cached-or-recomputed snapshot for (source, cid). An empty
// cid means "newest transcript of that source"; the resolved id is returned.
func (m *Monitor) Context(source protocol.Source, cid string) (protocol.ContextStats, string, error) {
	resolved := cid
	if resolved == "" {
		l, err := m.LatestCID(source)
		if err != nil {
			return protocol.ContextStats{}, "", err
		}
		resolved = l
	}
	path := m.TranscriptPath(source, resolved)
	st, err := os.Stat(path)
	if err != nil {
		return protocol.ContextStats{}, resolved, fmt.Errorf("%w: %v", ErrNoSession, err)
	}

	key := string(source) + "|" + strings.ToLower(resolved)
	m.mu.Lock()
	cached, ok := m.cache[key]
	if ok && cached.mtimeMs == st.ModTime().UnixMilli() && cached.size == st.Size() {
		snap := cached.snapshot
		snap.ServerNowMs = m.now().UnixMilli() // freshness light must not freeze
		m.mu.Unlock()
		return snap, resolved, nil
	}
	now := m.now()
	m.mu.Unlock()

	// Incremental tail: the file only grew and its first 512 bytes are
	// byte-identical, so parse just the new complete lines past offset and
	// fold them into the cached accumulator.
	if ok && cached.offset > 0 && st.Size() > cached.offset {
		if acc, consumed, tailOK := readTranscriptTail(path, cached); tailOK {
			snap := acc.Snapshot(now)
			m.mu.Lock()
			m.storeLocked(key, entry{
				mtimeMs: st.ModTime().UnixMilli(), size: st.Size(), snapshot: snap,
				offset: cached.offset + consumed, headHash: cached.headHash, acc: acc,
			})
			m.mu.Unlock()
			return snap, resolved, nil
		}
	}

	acc, offset, head, err := readTranscriptFull(path)
	if err != nil {
		return protocol.ContextStats{}, resolved, err
	}
	snap := acc.Snapshot(now)

	m.mu.Lock()
	m.storeLocked(key, entry{mtimeMs: st.ModTime().UnixMilli(), size: st.Size(), snapshot: snap,
		offset: offset, headHash: head, acc: acc})
	m.mu.Unlock()
	return snap, resolved, nil
}

func (m *Monitor) storeLocked(key string, e entry) {
	if _, exists := m.cache[key]; !exists {
		m.order = append(m.order, key)
	}
	m.cache[key] = &e
	for len(m.order) > cacheSize {
		oldest := m.order[0]
		m.order = m.order[1:]
		delete(m.cache, oldest)
	}
}

func readTranscript(path string) ([]metrics.Record, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return metrics.Parse(bufio.NewScanner(f))
}

// readTranscriptFull parses a whole transcript into an accumulator and
// reports how many leading bytes were consumed at a newline boundary plus
// the head hash, which is what an incremental tail later resumes from.
func readTranscriptFull(path string) (acc metrics.Accumulator, offset int64, head [32]byte, err error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return acc, 0, head, err
	}
	head = headHashOf(data)
	consumed := completePrefixLen(data)
	recs, _ := metrics.Parse(bufio.NewScanner(bytes.NewReader(data[:consumed])))
	acc.AddAll(recs)
	return acc, int64(consumed), head, nil
}

// readTranscriptTail tries to extend the cached accumulator from offset.
// ok is false when the file was truncated or rewritten (caller falls back
// to a full read). A tail with no complete line yet is ok with consumed=0
// and the accumulator unchanged.
func readTranscriptTail(path string, prev *entry) (acc metrics.Accumulator, consumed int64, ok bool) {
	f, err := os.Open(path)
	if err != nil {
		return prev.acc, 0, false
	}
	defer f.Close()
	buf := make([]byte, 512)
	n, _ := io.ReadFull(f, buf)
	if sha256.Sum256(buf[:n]) != prev.headHash {
		return prev.acc, 0, false
	}
	if _, err := f.Seek(prev.offset, io.SeekStart); err != nil {
		return prev.acc, 0, false
	}
	tail, err := io.ReadAll(f)
	if err != nil {
		return prev.acc, 0, false
	}
	consumed = int64(completePrefixLen(tail))
	acc = prev.acc
	if consumed > 0 {
		more, _ := metrics.Parse(bufio.NewScanner(bytes.NewReader(tail[:consumed])))
		acc.AddAll(more)
	}
	return acc, consumed, true
}

func headHashOf(data []byte) [32]byte {
	n := min(len(data), 512)
	return sha256.Sum256(data[:n])
}

// completePrefixLen is the length of data up to and including its last
// newline (0 when there is none): only whole lines may be consumed, so a
// line the host is still writing is picked up next poll, never skipped.
func completePrefixLen(data []byte) int {
	if i := bytes.LastIndexByte(data, '\n'); i >= 0 {
		return i + 1
	}
	return 0
}

// Status is the one-shot aggregate the drawer renders.
func (m *Monitor) Status(ctx context.Context, source protocol.Source, cid string) protocol.MonitorStatus {
	out := protocol.MonitorStatus{Source: source, CID: cid, AtMs: m.now().UnixMilli()}
	if snap, resolved, err := m.Context(source, cid); err == nil {
		out.Context = &snap
		out.CID = resolved
	} else {
		out.Error = err.Error()
	}
	out.Quota = m.Quota(ctx, false)
	if out.CID != "" {
		out.SwarmActive, out.SwarmMembers = m.swarm(source, out.CID)
	}
	out.AtMs = m.now().UnixMilli()
	return out
}

// Quota returns the Gemini-only quota slice, refreshing it when the 60 second
// TTL expired or force is set. Failures are cached too so a broken login does
// not spawn a process on every poll.
func (m *Monitor) Quota(ctx context.Context, force bool) *protocol.Quota {
	m.quotaMu.Lock()
	defer m.quotaMu.Unlock()

	now := m.now()
	if !force && m.quota != nil && now.Sub(m.quotaAt) < quotaTTL {
		q := *m.quota
		q.Stale = now.Sub(m.quotaAt) >= quotaTTL
		return &q
	}

	raw, err := m.runner(ctx, m.exe, "usage", "--json")
	if err != nil {
		q := protocol.Quota{FetchedAtMs: now.UnixMilli(), Stale: true, Error: friendlyUsageError(err)}
		if m.quota != nil { // keep the last good numbers visible
			prev := *m.quota
			prev.Stale = true
			prev.Error = q.Error
			prev.FetchedAtMs = q.FetchedAtMs
			m.quota = &prev
			m.quotaAt = now
			out := prev
			return &out
		}
		m.quota = &q
		m.quotaAt = now
		return &q
	}

	q, err := parseUsage(raw)
	if err != nil {
		q = protocol.Quota{FetchedAtMs: now.UnixMilli(), Stale: true, Error: err.Error()}
	} else {
		q.FetchedAtMs = now.UnixMilli()
	}
	m.quota = &q
	m.quotaAt = now
	out := q
	return &out
}

func friendlyUsageError(err error) string {
	if errors.Is(err, exec.ErrNotFound) {
		return "找不到 agy.exe，无法读取官方配额"
	}
	return "agy usage --json 执行失败：" + err.Error()
}

// usageEnvelope is the real shape of `agy usage --json` (probed against
// agy 1.5.26): the quota lives under command.data.groups[].buckets[] and the
// `response` string is only a pre-rendered TSV.
type usageEnvelope struct {
	Status  string `json:"status"`
	Command struct {
		Name string `json:"name"`
		Data struct {
			Groups []struct {
				Name    string `json:"name"`
				Buckets []struct {
					ID                string  `json:"id"`
					Name              string  `json:"name"`
					Window            string  `json:"window"`
					RemainingFraction float64 `json:"remaining_fraction"`
					ResetTime         string  `json:"reset_time"`
				} `json:"buckets"`
			} `json:"groups"`
		} `json:"data"`
	} `json:"command"`
}

// parseUsage keeps only the Gemini Models group.
func parseUsage(raw []byte) (protocol.Quota, error) {
	var env usageEnvelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return protocol.Quota{}, fmt.Errorf("agy usage 输出不是合法 JSON: %w", err)
	}
	if env.Status != "" && env.Status != "SUCCESS" {
		return protocol.Quota{}, fmt.Errorf("agy usage 返回状态 %s", env.Status)
	}
	q := protocol.Quota{}
	found := false
	for _, g := range env.Command.Data.Groups {
		if !strings.EqualFold(strings.TrimSpace(g.Name), "Gemini Models") {
			continue
		}
		found = true
		for _, b := range g.Buckets {
			w := &protocol.QuotaWindow{
				RemainingPct: round1(b.RemainingFraction * 100),
				ResetAt:      b.ResetTime,
			}
			if t, err := time.Parse(time.RFC3339, b.ResetTime); err == nil && t.Year() > 1971 {
				w.ResetAtMs = t.UnixMilli()
			}
			switch b.Window {
			case "weekly":
				q.Weekly = w
			case "5h":
				q.FiveHour = w
			}
		}
	}
	if !found {
		return protocol.Quota{}, errors.New("agy usage 输出里没有 Gemini Models 分组")
	}
	return q, nil
}

func round1(v float64) float64 { return float64(int(v*10+0.5)) / 10 }

// swarm is strictly best-effort: it looks for a swarm manifest the coordinator
// may have written under the session, and reports false when it cannot read
// one. It never returns an error.
func (m *Monitor) swarm(source protocol.Source, cid string) (bool, []string) {
	root := filepath.Join(m.BrainDir(source), cid)
	candidates := []string{
		filepath.Join(root, ".system_generated", "swarm.json"),
		filepath.Join(root, ".system_generated", "swarm", "manifest.json"),
		filepath.Join(root, "scratch", "swarm", "swarm.json"),
	}
	// Also accept any *.json directly named swarm-*.json one level down.
	if ents, err := os.ReadDir(filepath.Join(root, ".system_generated")); err == nil {
		for _, e := range ents {
			if !e.IsDir() && strings.HasPrefix(strings.ToLower(e.Name()), "swarm") && strings.HasSuffix(e.Name(), ".json") {
				candidates = append(candidates, filepath.Join(root, ".system_generated", e.Name()))
			}
		}
	}
	for _, path := range candidates {
		b, err := os.ReadFile(path)
		if err != nil {
			continue
		}
		var doc struct {
			Active  *bool `json:"active"`
			Members []struct {
				Name   string `json:"name"`
				Role   string `json:"role"`
				Status string `json:"status"`
			} `json:"members"`
		}
		if json.Unmarshal(b, &doc) != nil {
			continue
		}
		var active []string
		for _, mem := range doc.Members {
			if strings.EqualFold(mem.Role, "coordinator") || strings.EqualFold(mem.Role, "narrator") {
				continue
			}
			switch strings.ToLower(mem.Status) {
			case "running", "active", "working", "busy", "in_progress":
				active = append(active, mem.Name)
			}
		}
		if doc.Active != nil && !*doc.Active {
			return false, nil
		}
		if len(active) > 0 {
			sort.Strings(active)
			return true, active
		}
		return false, nil
	}
	return false, nil
}

func runCommand(ctx context.Context, name string, args ...string) ([]byte, error) {
	cctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	cmd := exec.CommandContext(cctx, name, args...)
	var stderr strings.Builder
	cmd.Stderr = &stderr
	out, err := cmd.Output()
	if err != nil {
		msg := strings.TrimSpace(stderr.String())
		if msg != "" {
			return nil, fmt.Errorf("%w: %s", err, msg)
		}
		return nil, err
	}
	return out, nil
}
