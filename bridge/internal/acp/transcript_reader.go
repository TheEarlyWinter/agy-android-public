package acp

// v1.3.1 read channel: the deterministic transcript reader.
//
// Up to v1.3.0 every chat read went through `agy acp session/close` +
// `session/load`: 3.6s on a 2,000-line session, linear in its length, and
// only as fresh as the worker's memory. But the desktop app already writes
// the whole session to disk as JSONL, in order, as it goes. So the bridge
// reads that file instead:
//
//	desktop app --append--> transcript_full.jsonl (preferred: no truncation)
//	                        transcript.jsonl      (fallback)
//	                              |
//	              stat + Seek(lastOffset) + decode the appended lines
//	                              |
//	      one timeline: deterministic Seq, per-message revision, appended and
//	      updated messages returned together
//
// The reader is the ONLY numbering authority for a session that has a
// transcript, so HistoryQuery and the sync watcher cannot disagree with each
// other, and a rebuild of the same file always reproduces the same Seq/IDs
// (which is why a phone can safely rebuild its cache instead of merging two
// numbering schemes).
//
// Schema notes, all measured on this machine's 131 sessions (and on the
// 17,711-line session used by the benchmark):
//
//   - record types are USER_INPUT / PLANNER_RESPONSE / GENERIC /
//     SYSTEM_MESSAGE / CHECKPOINT plus ERROR_MESSAGE, which the plan did not
//     know about: it carries `error` and no `content`. It is mapped to a
//     RoleSystem bubble (the phone must see why a turn died) and the newest
//     running tool card is marked failed.
//   - tool_calls[i].args is a JSON object in 27,678/27,678 calls here. The
//     plan describes a doubly-encoded string form, which does not occur in
//     this data but costs nothing to support: unquoteToolArg only unquotes a
//     value that is itself a quoted JSON string and passes everything else
//     through untouched.
//   - a tool result is written as a GENERIC record whose step_index is
//     (planner step + the tool's 1-based position in that planner record).
//     All 10,143 GENERIC results in the big session satisfy that identity,
//     so results are matched by arithmetic rather than by queue order — a
//     dropped record then cannot shift every later result onto the wrong
//     tool.
//   - transcript_full.jsonl and transcript.jsonl have identical line counts
//     (131/131 sessions), but the compact file truncates content: 2,982
//     lines differ in content length in the big session. Full is therefore
//     preferred, exactly as the plan says.
//   - created_at is RFC3339 without a fraction ("2026-11-14T16:00:00Z").

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"agy-android/shared/protocol"
)

const (
	// transcriptFullFile is authoritative: PLANNER_RESPONSE.content and
	// USER_INPUT.content are not truncated in it.
	transcriptFullFile = "transcript_full.jsonl"
	// transcriptCompactFile is the fallback the desktop app also writes.
	transcriptCompactFile = "transcript.jsonl"

	// maxTranscriptLine bounds one line. The longest line on this machine is
	// 79,139 bytes, so 16 MiB is three orders of magnitude of headroom while
	// still refusing to buffer a corrupt multi-gigabyte line.
	maxTranscriptLine = 16 << 20

	// transcriptToolOutputBytes mirrors the tool output cap normalize.go
	// already applies, so a card looks the same whichever channel built it.
	transcriptToolOutputBytes = 4096

	// transcriptCacheLimit is how many sessions keep a warm reader (and thus
	// their parsed timeline) before the least recently used is dropped.
	transcriptCacheLimit = 32

	// transcriptPendingLimit bounds the tool slots awaiting a GENERIC
	// result; the queue can only grow if a session is truncated mid-step,
	// and a long-lived bridge must not accumulate them forever.
	transcriptPendingLimit = 512
)

// transcriptReaderMedia is the media[] element shape. Fields the timeline does
// not render (model, input_tokens, cache_read_tokens, output_tokens) are
// deliberately absent: both the scanner and the fallback decoder ignore keys
// nobody declares, which is what keeps this reader tolerant of the host adding
// fields.
type transcriptReaderMedia struct {
	MIMEType string `json:"mime_type"`
	URI      string `json:"uri"`
}

// transcriptSlot is one tool call waiting for its result. step is the
// step_index of the PLANNER_RESPONSE that issued it and ord is its 1-based
// position inside that record, so the expected result step is step+ord.
type transcriptSlot struct {
	step int
	ord  int
	pos  int // index into msgs of the RoleTool message
	done bool
}

// transcriptReader is the whole state of one (source, cid) read channel: the
// file it follows, how far it has read, and the timeline built so far.
//
// mu guards everything; each session has its own lock, so a slow read of one
// session never blocks another. The evicted-but-still-referenced case is
// safe because Seq/ID derive from file position: a fresh reader reproduces
// the same numbers, and revisions come from a store-wide counter so a
// cursor is never invalidated by a rebuild.
type transcriptReader struct {
	mu sync.Mutex

	revGen *atomic.Uint64
	cid    string
	short  string
	logDir string
	// brainDir is the session's brain/<cid>: the containment root for every
	// image path this reader accepts.
	brainDir string

	path    string
	offset  int64
	size    int64
	mtimeMs int64
	primed  bool
	// fileID is the identity key (device+inode / volume+file-index) of
	// the file at the last successful refresh, so a same-path
	// replacement is recognised even when size and mtime both survive
	// (audit A03). Empty means unknown: the check is skipped, never
	// guessed. os.SameFile cannot do this job on Windows (it has no
	// file index from os.Stat), hence fileIdentityKey by handle.
	fileID string
	// prefixHash is a running FNV-1a hash of the consumed bytes
	// [0, offset), maintained as blocks are consumed: zero extra reads
	// on the append path, and the equal-length-rewrite check re-hashes
	// the prefix only when the signature moved but the size did not.
	prefixHash uint64
	// Sampled prefix fingerprint (first/middle/tail windows of the
	// consumed region, re-anchored after every consuming read). A
	// growing rewrite that changes the already-consumed prefix is
	// caught here in O(1) reads; detection boundary: a rewrite that
	// changes ONLY unsampled interior bytes while growing is missed.
	sampleValid bool
	sampleOff   [3]int64
	sampleLen   [3]int64
	sampleHash  [3]uint64
	// tailKeep holds the last ≤window consumed bytes verbatim, so the
	// tail sample after a read hashes memory instead of re-reading.
	tailKeep []byte
	// buf is the reusable read block for the appended region.
	buf []byte

	msgs    []protocol.Message
	revs    []uint64
	pending []transcriptSlot
	// steps is the newest update_steps checklist seen in the file (a full
	// replacement, never a patch), nil until the first one.
	steps           []protocol.TodoStep
	nextSeq         int64
	rev             uint64
	resets          uint64
	ignored         int
	lastAssistantMs int64
	// lastModel is the newest PLANNER_RESPONSE.model seen in the file;
	// a cold bridge backfills its session config axes from it (v1.4.1).
	lastModel string
	// rebuilt is set by every freshly constructed reader (a first read, an
	// LRU re-creation, a new bridge process) and consumed by the first
	// non-empty delta. Without it that delta looks like a plain append whose
	// revisions all happen to be new, so the phone would merge a whole
	// re-numbered timeline into its cache instead of replacing it.
	rebuilt bool
}

// transcriptDelta is one incremental read: the messages whose revision moved
// past the caller's cursor — appended AND updated in place — plus the frame
// facts the WS layer needs.
type transcriptDelta struct {
	Messages        []protocol.Message
	TotalSeq        int64
	LastAssistantAt int64
	// Steps is the checklist as of this delta (the full list), or nil when the
	// file has never carried one.
	Steps   []protocol.TodoStep
	Changed bool
	// Reset means the file was rewritten or replaced, or this reader was
	// rebuilt from scratch: the phone's cursor no longer describes this
	// timeline and it must rebuild from a full fetch. Messages then holds the
	// entire timeline. The WS layer sends this as the frame's
	// `stale_baseline` bit, so a phone that cannot see the file learns the
	// same thing from the frame alone.
	Reset bool
	Rev   uint64
	// Resets is the reader's reset counter, the caller's cursor half for
	// "has this timeline been rebuilt since I last looked".
	Resets uint64
}

// transcriptTranslation is the newest state of one reader, for a full fetch.
type transcriptTimeline struct {
	Messages        []protocol.Message
	TotalSeq        int64
	LastAssistantAt int64
	// LastModel is the newest PLANNER_RESPONSE.model in the file (""
	// when no planner row carried one).
	LastModel string
	// Steps is the newest checklist the file carries (nil when none).
	Steps      []protocol.TodoStep
	ResetCount uint64
	Rev        uint64
	Ignored    int
}

// TranscriptStore keeps one warm reader per session, LRU-bounded.
type TranscriptStore struct {
	mu      sync.Mutex
	readers map[string]*transcriptReader
	order   []string // least recently used first
	revGen  atomic.Uint64
}

// NewTranscriptStore builds an empty store.
func NewTranscriptStore() *TranscriptStore {
	return &TranscriptStore{readers: map[string]*transcriptReader{}}
}

func (st *TranscriptStore) key(src protocol.Source, cid string) string {
	return string(src) + "|" + cid
}

// get returns the reader for one session, creating (or re-creating after an
// eviction) it as needed. logDir is the directory holding the transcript
// files; brainDir is the containment root for image paths.
func (st *TranscriptStore) get(src protocol.Source, cid, logDir, brainDir string) *transcriptReader {
	key := st.key(src, cid)
	st.mu.Lock()
	defer st.mu.Unlock()
	if r := st.readers[key]; r != nil {
		st.touchLocked(key)
		return r
	}
	short := cid
	if len(short) > 8 {
		short = short[:8]
	}
	r := &transcriptReader{
		revGen: &st.revGen, cid: cid, short: short,
		logDir: logDir, brainDir: brainDir,
		rebuilt: true,
	}
	st.readers[key] = r
	st.order = append(st.order, key)
	for len(st.order) > transcriptCacheLimit {
		oldest := st.order[0]
		st.order = st.order[1:]
		delete(st.readers, oldest)
	}
	return r
}

func (st *TranscriptStore) touchLocked(key string) {
	for i, k := range st.order {
		if k != key {
			continue
		}
		if i == len(st.order)-1 {
			return
		}
		st.order = append(st.order[:i], st.order[i+1:]...)
		st.order = append(st.order, key)
		return
	}
	st.order = append(st.order, key)
}

// size reports how many readers are cached (tests and diagnostics).
func (st *TranscriptStore) size() int {
	st.mu.Lock()
	defer st.mu.Unlock()
	return len(st.readers)
}

// ---------------------------------------------------------------------------
// reading
// ---------------------------------------------------------------------------

var errNoTranscript = errors.New("no transcript on disk")

// FNV-1a 64: the prefix fingerprint primitive (no allocation, one pass).
const (
	fnvOffset64 = 14695981039346656037
	fnvPrime64  = 1099511628211
)

func fnvUpdate64(h uint64, b []byte) uint64 {
	for _, c := range b {
		h ^= uint64(c)
		h *= fnvPrime64
	}
	return h
}

// identityOfPath opens path briefly to read its file-identity key
// (metadata only, no data reads). Empty when opening or identifying
// fails — callers treat unknown as "no identity evidence".
func identityOfPath(path string) string {
	f, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer f.Close()
	id, _ := fileIdentityKey(f)
	return id
}

// transcriptSampleWindow is the largest sampled span of the consumed
// prefix (audit A03).
const transcriptSampleWindow = 4096

// sampleWindows returns the (offset,length) of the first/middle/tail
// fingerprint windows inside [0, offset): anchored at the start, the
// middle, and the end of what has been consumed so far.
func sampleWindows(offset int64) (offs, lens [3]int64) {
	if offset <= 0 {
		return offs, lens
	}
	length := offset
	if length > transcriptSampleWindow {
		length = transcriptSampleWindow
	}
	mid := offset/2 - length/2
	if mid < 0 {
		mid = 0
	}
	if mid+length > offset {
		mid = offset - length
	}
	return [3]int64{0, mid, offset - length}, [3]int64{length, length, length}
}

func readWindowHash(f *os.File, off, length int64) (uint64, bool) {
	if length <= 0 {
		return fnvOffset64, true
	}
	buf := make([]byte, length)
	n, err := f.ReadAt(buf, off)
	if err != nil && n == 0 {
		return 0, false
	}
	if int64(n) != length {
		return 0, false
	}
	return fnvUpdate64(fnvOffset64, buf), true
}

// captureSamples (re)anchors the sampled fingerprint at the current
// consumed offset. Called after every consuming read; the tail window
// usually hashes the retained tailKeep bytes and the first window is
// kept once full-size, leaving at most the middle window to re-read.
func (r *transcriptReader) captureSamples(f *os.File) {
	if r.offset <= 0 {
		r.sampleValid = false
		return
	}
	offs, lens := sampleWindows(r.offset)
	for i := range offs {
		if i == 0 && r.sampleValid && r.sampleOff[0] == offs[0] && r.sampleLen[0] == lens[0] {
			continue // first window already captured at this anchor
		}
		if i == 2 && int64(len(r.tailKeep)) == lens[2] {
			r.sampleOff[i], r.sampleLen[i] = offs[i], lens[i]
			r.sampleHash[i] = fnvUpdate64(fnvOffset64, r.tailKeep)
			continue
		}
		h, ok := readWindowHash(f, offs[i], lens[i])
		if !ok {
			r.sampleValid = false
			return
		}
		r.sampleOff[i], r.sampleLen[i], r.sampleHash[i] = offs[i], lens[i], h
	}
	r.sampleValid = true
}

// retainTail keeps the last ≤window consumed bytes for captureSamples.
func (r *transcriptReader) retainTail(b []byte) {
	if len(b) >= transcriptSampleWindow {
		r.tailKeep = append(r.tailKeep[:0], b[len(b)-transcriptSampleWindow:]...)
		return
	}
	r.tailKeep = append(r.tailKeep, b...)
	if len(r.tailKeep) > transcriptSampleWindow {
		r.tailKeep = append([]byte(nil), r.tailKeep[len(r.tailKeep)-transcriptSampleWindow:]...)
	}
}

// samplesMatch reports whether the sampled windows still hash to what
// was captured. Anchors are the stored ones: a pure append leaves those
// bytes untouched, a prefix rewrite does not.
func (r *transcriptReader) samplesMatch(f *os.File) bool {
	if !r.sampleValid || r.offset <= 0 {
		return true
	}
	for i := range r.sampleOff {
		if r.sampleLen[i] <= 0 {
			continue
		}
		h, ok := readWindowHash(f, r.sampleOff[i], r.sampleLen[i])
		if !ok || h != r.sampleHash[i] {
			return false
		}
	}
	return true
}

// prefixHashMatches re-hashes the consumed prefix [0, offset) from disk
// and compares against the running fingerprint. Only called when the
// file stopped growing but its signature moved (touch vs equal-length
// rewrite), so the O(prefix) read stays off the append hot path.
func (r *transcriptReader) prefixHashMatches(path string) bool {
	if r.offset <= 0 {
		return r.prefixHash == fnvOffset64
	}
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	var h uint64 = fnvOffset64
	buf := make([]byte, 256<<10)
	for pos := int64(0); pos < r.offset; {
		want := int64(len(buf))
		if left := r.offset - pos; left < want {
			want = left
		}
		n, rerr := f.ReadAt(buf[:want], pos)
		if n <= 0 {
			return false
		}
		h = fnvUpdate64(h, buf[:n])
		pos += int64(n)
		if rerr != nil {
			break
		}
	}
	return h == r.prefixHash
}

// refresh stats the file and decodes whatever complete lines were appended
// since the last call. Unchanged (size, mtime) is a stat and a return.
func (r *transcriptReader) refresh() (bool, error) {
	path := filepath.Join(r.logDir, transcriptFullFile)
	st, err := os.Stat(path)
	if err != nil {
		path = filepath.Join(r.logDir, transcriptCompactFile)
		if st, err = os.Stat(path); err != nil {
			return false, errNoTranscript
		}
	}
	if !st.Mode().IsRegular() {
		return false, errNoTranscript
	}
	size, mtimeMs := st.Size(), st.ModTime().UnixMilli()
	// Identity first (audit A03): a same-path replacement can preserve
	// size and even mtime, so the unchanged fast path must verify this
	// is still the file we primed on. The check costs one metadata-only
	// open on signature hits; data reads stay zero.
	samePath := r.primed && r.path == path
	identityChanged := false
	// Identity is only consulted when the (size, mtime) signature says
	// "unchanged": a replacement that also grew or re-timestamped is
	// caught by the prefix/sample checks below, and a pure append
	// recaptures identity from the read handle for free.
	if samePath && r.fileID != "" && r.size == size && r.mtimeMs == mtimeMs {
		if id := identityOfPath(path); id != "" && id != r.fileID {
			identityChanged = true
		}
	}
	if samePath && !identityChanged && r.size == size && r.mtimeMs == mtimeMs {
		return false, nil // unchanged: zero data reads
	}
	reset := !r.primed || !samePath || identityChanged || size < r.offset
	if !reset && size == r.offset {
		// The signature moved but the length did not: a touch (bytes
		// identical) or an equal-length rewrite. Re-hash the consumed
		// prefix to tell them apart; this runs only when growth has
		// stopped, never on the append path.
		if r.mtimeMs == mtimeMs || r.prefixHashMatches(path) {
			r.path, r.size, r.mtimeMs, r.primed = path, size, mtimeMs, true
			if id := identityOfPath(path); id != "" {
				r.fileID = id
			}
			return false, nil
		}
		reset = true // equal-length rewrite: rebuild below
	}
	if reset {
		// New file, replacement, or the host truncated/rewrote it:
		// numbering restarts from the first line and the caller is
		// told to rebuild.
		if r.primed {
			r.resets++
		}
		r.resetLocked()
	}
	if size == r.offset {
		r.path, r.size, r.mtimeMs, r.primed = path, size, mtimeMs, true
		r.fileID = identityOfPath(path)
		return false, nil
	}

	f, err := os.Open(path)
	if err != nil {
		return false, err
	}
	defer f.Close()

	if r.offset > 0 && !r.samplesMatch(f) {
		// Growing rewrite changed the already-consumed prefix (sampled
		// windows): incrementing from the old offset would stitch two
		// timelines together. Rebuild from zero instead.
		r.resets++
		r.resetLocked()
	}

	// The appended region is read in large blocks and split by hand rather
	// than with bufio.ReadBytes, which allocates a fresh slice for every line
	// (17,711 of them on the benchmark session, ~90ms of pure garbage).
	//
	// A trailing line without its newline is still being written: it is left
	// on disk, offset does not advance, and the next poll decodes it whole.
	// This is what makes a partially flushed line impossible to see.
	var consumed int64
	const blockBase = int64(1 << 20)
	grown := blockBase
	for {
		left := size - r.offset - consumed
		if left <= 0 {
			break
		}
		chunk := grown
		if chunk > left {
			chunk = left
		}
		if cap(r.buf) < int(chunk) {
			r.buf = make([]byte, chunk)
		}
		block := r.buf[:chunk]
		n, rerr := f.ReadAt(block, r.offset+consumed)
		if n == 0 && rerr != nil {
			break
		}
		block = block[:n]
		consumedBefore := consumed
		start, lines := 0, 0
		for {
			nl := bytes.IndexByte(block[start:], '\n')
			if nl < 0 {
				break
			}
			line := block[start : start+nl] // without the newline
			consumed += int64(nl + 1)
			start += nl + 1
			lines++
			if len(line)+1 > maxTranscriptLine {
				r.ignored++
			} else {
				r.consumeLine(line)
			}
		}
		if lines > 0 {
			// Fingerprint exactly the bytes this block consumed, and
			// retain the tail for the next sample capture.
			delta := block[:consumed-consumedBefore]
			r.prefixHash = fnvUpdate64(r.prefixHash, delta)
			r.retainTail(delta)
		}
		if lines == 0 {
			if chunk >= left || n < int(chunk) {
				// The block already reaches the end of the file and holds no
				// complete line: it is a half-written line, so nothing is
				// consumed and the next poll decodes it whole.
				break
			}
			// Not one complete line in a full block: a single line is longer
			// than the block. Grow it (up to the single-line guard) and read
			// the same range again.
			if grown >= maxTranscriptLine {
				r.ignored++
				consumed += int64(n)
				r.prefixHash = fnvUpdate64(r.prefixHash, block[:n])
				r.retainTail(block[:n])
				grown = blockBase
				continue
			}
			grown *= 4
			if grown > maxTranscriptLine {
				grown = maxTranscriptLine
			}
			continue
		}
		grown = blockBase
		if n < int(chunk) {
			break // the file ended inside this block
		}
	}
	r.offset += consumed
	if consumed > 0 {
		r.captureSamples(f)
	}
	if id, ok := fileIdentityKey(f); ok {
		r.fileID = id
	}
	r.path, r.size, r.mtimeMs, r.primed = path, size, mtimeMs, true
	return consumed > 0, nil
}

func (r *transcriptReader) resetLocked() {
	r.msgs = nil
	r.revs = nil
	r.pending = nil
	r.steps = nil
	r.nextSeq = 0
	r.lastAssistantMs = 0
	r.offset = 0
	r.primed = false
	r.fileID = ""
	r.prefixHash = fnvOffset64
	r.tailKeep = nil
	r.sampleValid = false
	r.sampleOff, r.sampleLen, r.sampleHash = [3]int64{}, [3]int64{}, [3]uint64{}
}

func (r *transcriptReader) consumeLine(line []byte) {
	// The byte scanner handles every shape the host actually writes; anything
	// it is unsure about goes through encoding/json, which is correct but an
	// order of magnitude slower (see transcript_scan.go).
	rec, ok := scanTranscriptRow(line)
	if !ok {
		decoded, err := decodeTranscriptRow(line)
		if err != nil {
			// A single unreadable line must never stop the stream: count it
			// and keep going, so one corrupt row cannot swallow the rest.
			r.ignored++
			return
		}
		rec = decoded
	}
	r.apply(rec)
}

func (r *transcriptReader) nextRev() uint64 {
	r.rev = r.revGen.Add(1)
	return r.rev
}

func (r *transcriptReader) appendMsg(role protocol.Role, atMs int64) int {
	r.nextSeq++
	// Built by hand rather than with fmt.Sprintf: a 20,000-message session is
	// 20,000 of these on the cold path, and the format is fixed.
	var id strings.Builder
	id.Grow(len(r.short) + 24)
	id.WriteString(r.short)
	id.WriteByte('-')
	id.WriteString(strconv.FormatInt(r.nextSeq, 10))
	id.WriteByte('-')
	id.WriteString(string(role))
	r.msgs = append(r.msgs, protocol.Message{
		ID:   id.String(),
		Role: role,
		Seq:  r.nextSeq,
		AtMs: atMs,
	})
	r.revs = append(r.revs, r.nextRev())
	return len(r.msgs) - 1
}

// ---------------------------------------------------------------------------
// record mapping
// ---------------------------------------------------------------------------

func (r *transcriptReader) apply(rec transcriptRow) {
	switch strings.ToUpper(rec.Type) {
	case "USER_INPUT":
		r.applyUser(rec)
	case "PLANNER_RESPONSE":
		r.applyPlanner(rec)
	case "GENERIC", "VIEW_FILE", "LIST_DIRECTORY":
		// A tool result is not always written as GENERIC: the CLI host writes
		// VIEW_FILE for a view_file result and LIST_DIRECTORY for a list_dir
		// one (7 + 3 rows across this machine's 153 sessions). Dropping them
		// leaves the card stuck on "running" with no output forever — and,
		// worse, lets matchSlot's fallback claim the NEXT generic result for
		// that still-open card, printing one tool's output under another
		// tool's title. Same shape as GENERIC: status, banners, cap, slot.
		r.applyGeneric(rec)
	case "SYSTEM_MESSAGE":
		r.applySystem(rec)
	case "ERROR_MESSAGE":
		r.applyError(rec)
	case "CHECKPOINT":
		// A compaction summary: the agent's own bookkeeping. No bubble — the
		// chat renders nothing for it, same as the ACP replay.
	case "CONVERSATION_HISTORY":
		// Also pure bookkeeping, and it has no content field at all (4 rows on
		// this machine, all in CLI sessions). The history itself is already on
		// disk line by line, so re-rendering this marker would only duplicate
		// the conversation in the chat.
	}
}

func (r *transcriptReader) applyUser(rec transcriptRow) {
	content := rec.Content
	text := userInputBody(content)
	images := r.userImages(rec, content)
	if text == "" && len(images) == 0 {
		return // a bare settings-change ping is not a chat line
	}
	idx := r.appendMsg(protocol.RoleUser, parseTranscriptTime(rec.CreatedAt))
	r.msgs[idx].Text = text
	r.msgs[idx].Images = images
}

func (r *transcriptReader) applyPlanner(rec transcriptRow) {
	atMs := parseTranscriptTime(rec.CreatedAt)
	if strings.TrimSpace(rec.Model) != "" {
		r.lastModel = strings.TrimSpace(rec.Model)
	}
	// Order matches how the model emits a step — think, then transitional
	// text, then the tool calls — and matches the ACP replay the phone has
	// been rendering.
	if strings.TrimSpace(rec.Thinking) != "" {
		idx := r.appendMsg(protocol.RoleThought, atMs)
		r.msgs[idx].Thought = rec.Thinking
	}
	if text := rec.Content; strings.TrimSpace(text) != "" {
		idx := r.appendMsg(protocol.RoleAssistant, atMs)
		r.msgs[idx].Text = text
		// The list's unread marker is driven by the newest reply's own time.
		if atMs > r.lastAssistantMs {
			r.lastAssistantMs = atMs
		}
	}
	for i, tc := range rec.ToolCalls {
		name := strings.TrimSpace(tc.Name)
		if name == "" {
			continue // an empty tool name is noise, not a card
		}
		// update_steps is the desktop checklist: a full replacement of the
		// step list, and the one place the on-disk channel carries it. It is
		// recorded before the tool card below so a reader that only ever sees
		// this line still reports the newest list.
		if isUpdateStepsTool(name) && tc.Args.Steps != nil {
			r.steps = cloneSteps(tc.Args.Steps)
		}
		idx := r.appendMsg(protocol.RoleTool, atMs)
		path := tc.Args.Path
		// protocol.ToolCall has no Name field: Title is what the phone
		// renders, so the tool's own name is the fallback title when there is
		// nothing more useful to show.
		call := &protocol.ToolCall{
			ID:      fmt.Sprintf("%s-%d-tool", r.short, r.msgs[idx].Seq),
			Title:   toolTitle(name, tc.Args, path),
			Kind:    toolKindOf(name),
			Status:  "running",
			Command: tc.Args.Command,
			Path:    path,
		}
		// An ask_question card in history shows its questions readably,
		// never the raw (sometimes doubly-escaped) args JSON (v1.4.1).
		if isQuestionTool("", name, "") && tc.Args.Questions != "" {
			call.Output = tc.Args.Questions
		}
		r.msgs[idx].Tool = call
		r.msgs[idx].Diff = toolDiff(tc.Args, path)
		r.pending = append(r.pending, transcriptSlot{step: rec.StepIndex, ord: i + 1, pos: idx})
	}
	if len(r.pending) > transcriptPendingLimit {
		r.trimPendingLocked()
	}
	if strings.EqualFold(rec.Status, "ERROR") && strings.TrimSpace(rec.Error) != "" {
		idx := r.appendMsg(protocol.RoleSystem, atMs)
		r.msgs[idx].Text = "模型调用失败：" + truncate(rec.Error, 512)
	}
}

// trimPendingLocked bounds the awaiting-result queue without ever throwing
// away a slot that is still waiting. The v1.3.1 first cut kept "the newest
// 512 entries", and on this machine's real data the trim fired 14,469 times
// — including once where the entry it dropped was still open, so that card
// could never receive its result and stayed on "running" forever.
//
// So the budget counts OPEN slots, not array entries: finished slots are the
// only ones that may be discarded (their card is already settled), and they
// are dropped oldest-first, which is the order that cannot matter. Only the
// pathological case of more than transcriptPendingLimit unfinished cards at
// once (a host rewriting the whole file) still drops open slots, and it keeps
// the newest ones: an abandoned card's result, if it ever comes, is older
// still, so the newest are the ones a real result can still match.
func (r *transcriptReader) trimPendingLocked() {
	open := 0
	for i := range r.pending {
		if !r.pending[i].done {
			open++
		}
	}
	out := make([]transcriptSlot, 0, transcriptPendingLimit)
	if open > transcriptPendingLimit {
		excess := open - transcriptPendingLimit
		for _, s := range r.pending {
			if !s.done && excess > 0 {
				excess--
				continue
			}
			out = append(out, s)
		}
		r.pending = out
		return
	}
	keepDone := transcriptPendingLimit - open
	for _, s := range r.pending {
		if s.done {
			if keepDone == 0 {
				continue
			}
			keepDone--
		}
		out = append(out, s)
	}
	r.pending = out
}

// matchSlot finds the tool card a GENERIC result belongs to.
//
// Primary rule (exact on all real data): a result's step_index equals the
// issuing planner step plus the tool's 1-based position in that record.
// Falling back to "the oldest slot still open" only matters for a session
// whose numbering the host changed; it keeps the result attached to *a* card
// instead of dropping it.
func (r *transcriptReader) matchSlot(genericStep int) (int, bool) {
	for i := range r.pending {
		s := &r.pending[i]
		if !s.done && s.step > 0 && s.step+s.ord == genericStep {
			return i, true
		}
	}
	for i := range r.pending {
		s := &r.pending[i]
		if !s.done && s.step > 0 && s.step < genericStep {
			return i, true
		}
	}
	return 0, false
}

func (r *transcriptReader) applyGeneric(rec transcriptRow) {
	slotIdx, ok := r.matchSlot(rec.StepIndex)
	if !ok {
		return // a result with no card (the log started mid-step): ignore
	}
	slot := &r.pending[slotIdx]
	if slot.pos >= len(r.msgs) || r.msgs[slot.pos].Tool == nil {
		slot.done = true
		return
	}
	msg := &r.msgs[slot.pos]
	if status := toolStatusOf(rec.Status); status != "" {
		msg.Tool.Status = status
	}
	if body := stripTranscriptBanners(rec.Content); strings.TrimSpace(body) != "" {
		msg.Tool.Output = truncate(body, transcriptToolOutputBytes)
	}
	if terminalStatuses[strings.ToUpper(rec.Status)] {
		slot.done = true
	}
	// Same Seq, new revision: this is the in-place update (a tool going green
	// or red, or filling in its output) the phone must upsert without a new
	// bubble.
	r.revs[slot.pos] = r.nextRev()
}

// applySystem handles the host's bookkeeping rows. They produce no bubble,
// but a background task finishing is the only signal that a long-running
// command actually completed, so the matching card is settled here.
func (r *transcriptReader) applySystem(rec transcriptRow) {
	body := rec.Content
	if !strings.Contains(body, `Task id "`) {
		return
	}
	switch {
	case strings.Contains(body, "finished with result:"):
		r.settleOldestRunningTool("completed")
	case strings.Contains(body, "was canceled with result:"):
		r.settleOldestRunningTool("failed")
	}
}

// applyError maps ERROR_MESSAGE, which the plan did not list: the host writes
// it when the model call itself failed (a 503 with no capacity is the common
// one). The phone gets a system bubble saying why the turn died, and the
// newest running tool card is marked failed — its slot stays open, so the
// retry's own GENERIC can still settle it correctly.
func (r *transcriptReader) applyError(rec transcriptRow) {
	text := strings.TrimSpace(rec.Error)
	if text == "" {
		text = strings.TrimSpace(rec.Content)
	}
	if text == "" {
		text = "未知错误"
	}
	idx := r.appendMsg(protocol.RoleSystem, parseTranscriptTime(rec.CreatedAt))
	r.msgs[idx].Text = "模型调用失败：" + truncate(text, 512)
	for i := len(r.msgs) - 1; i >= 0; i-- {
		if r.msgs[i].Tool == nil || r.msgs[i].Tool.Status != "running" {
			continue
		}
		r.msgs[i].Tool.Status = "failed"
		r.revs[i] = r.nextRev()
		break
	}
}

// settleOldestRunningTool marks the newest card that is still running as
// finished. The scan goes backwards: on a long session a system row arrives
// every few hundred records, and scanning from the start each time is what
// makes it quadratic (measured: 40ms of a 900ms cold read before this).
func (r *transcriptReader) settleOldestRunningTool(status string) {
	for i := len(r.msgs) - 1; i >= 0; i-- {
		if r.msgs[i].Tool == nil || r.msgs[i].Tool.Status != "running" {
			continue
		}
		r.msgs[i].Tool.Status = status
		r.revs[i] = r.nextRev()
		return
	}
}

// ---------------------------------------------------------------------------
// incremental output
// ---------------------------------------------------------------------------

// syncDelta refreshes and returns everything past the caller's cursors.
func (r *transcriptReader) syncDelta(sinceRev, sinceReset uint64) (transcriptDelta, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, err := r.refresh(); err != nil {
		return transcriptDelta{}, err
	}
	// Two independent reasons the caller's cursor cannot describe this
	// timeline any more: the file was truncated/rewritten (resets moved), or
	// this reader was built from scratch and its numbers — even when they
	// reproduce the same Seq, as they must — were never handed to this phone.
	// Both ride one bit, and it reaches the phone as `stale_baseline`.
	// A fresh reader with nothing decoded yet keeps the bit: an empty file is
	// not a baseline, and the frame that finally carries rows is the one that
	// must tell the phone to replace rather than merge.
	// A caller with no cursor (a phone that has never synced this session)
	// owns nothing to be stale against: its first delta is simply the whole
	// timeline, and asking it to rebuild would fetch the same rows twice.
	hasCursor := sinceRev > 0 || sinceReset > 0
	rebuilt := r.rebuilt && len(r.msgs) > 0 && hasCursor
	stale := r.resets != sinceReset || rebuilt
	if r.rebuilt && len(r.msgs) > 0 {
		r.rebuilt = false
	}
	delta := transcriptDelta{
		TotalSeq:        r.nextSeq,
		LastAssistantAt: r.lastAssistantMs,
		Steps:           cloneSteps(r.steps),
		Rev:             r.rev,
		Resets:          r.resets,
		Reset:           stale,
	}
	if stale {
		if rebuilt {
			r.rebuilt = false
		}
		// The cursor describes a timeline that no longer exists (or was never
		// delivered): hand back the whole thing, flagged, so the phone
		// rebuilds instead of merging two numberings.
		delta.Messages = cloneMessages(r.msgs)
		// A rewrite that left no rows is still news: the phone must clear.
		delta.Changed = true
		return delta, nil
	}
	for i := range r.msgs {
		if r.revs[i] > sinceRev {
			delta.Messages = append(delta.Messages, cloneMessage(r.msgs[i]))
		}
	}
	delta.Changed = len(delta.Messages) > 0
	return delta, nil
}

// timeline returns the whole current timeline (a full fetch).
func (r *transcriptReader) timeline() (transcriptTimeline, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, err := r.refresh(); err != nil {
		return transcriptTimeline{}, err
	}
	// A full fetch hands over the whole baseline, so any later increment is
	// a genuine increment of a timeline the caller now holds: the "rebuilt"
	// marker has done its job and must not turn the next delta into a second
	// replacement.
	if len(r.msgs) > 0 {
		r.rebuilt = false
	}
	return transcriptTimeline{
		Messages:        cloneMessages(r.msgs),
		TotalSeq:        r.nextSeq,
		LastAssistantAt: r.lastAssistantMs,
		LastModel:       r.lastModel,
		Steps:           cloneSteps(r.steps),
		ResetCount:      r.resets,
		Rev:             r.rev,
		Ignored:         r.ignored,
	}, nil
}

// stepsSnapshot returns the newest checklist without cloning the whole
// timeline: a session subscribe only needs the list, and a full fetch for it
// would clone thousands of messages nobody reads.
func (r *transcriptReader) stepsSnapshot() []protocol.TodoStep {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, err := r.refresh(); err != nil {
		return nil
	}
	return cloneSteps(r.steps)
}

// cloneMessages copies the slice and every message in it deeply enough that
// no caller can see a later in-place update.
func cloneMessages(in []protocol.Message) []protocol.Message {
	if in == nil {
		return nil
	}
	out := make([]protocol.Message, len(in))
	for i := range in {
		out[i] = cloneMessage(in[i])
	}
	return out
}

// cloneMessage detaches a message from the reader's mutable state.
//
// A Message's Tool is a POINTER and applyGeneric edits it in place (a card
// turning green, its output arriving). A shallow slice copy therefore shares
// that struct with the reader: the WS layer can be JSON-encoding a frame
// while the next append rewrites the very ToolCall it is reading. Copying
// here — at the boundary where state becomes a frame — is what makes the
// read channel race-free, and it is cheap: three small allocations per
// message that actually changed, none for the unchanged ones an incremental
// delta skips. Diff and Images are copied for the same reason (the diff is
// built once and never edited today, but it is a pointer into the same
// message; Images is a slice a caller could sort).
func cloneMessage(m protocol.Message) protocol.Message {
	if m.Tool != nil {
		tool := *m.Tool
		m.Tool = &tool
	}
	if m.Diff != nil {
		diff := *m.Diff
		m.Diff = &diff
	}
	if m.Images != nil {
		m.Images = append([]string(nil), m.Images...)
	}
	return m
}

// stamp is the disk identity the sync watcher compares, in the same shape the
// ACP path uses so ExternalChanged stays one comparison whichever channel
// serves the session.
func (r *transcriptReader) stamp() transcriptSig {
	r.mu.Lock()
	defer r.mu.Unlock()
	if !r.primed {
		return transcriptSig{}
	}
	return transcriptSig{mtimeMs: r.mtimeMs, size: r.size, valid: true}
}

// ---------------------------------------------------------------------------
// text helpers
// ---------------------------------------------------------------------------

// recordText decodes a `content` field. The host writes it as a JSON string;
// anything else (absent, null, an object) is treated as empty rather than
// guessed at.
func recordText(raw json.RawMessage) string {
	v := strings.TrimSpace(string(raw))
	if v == "" || v == "null" {
		return ""
	}
	var s string
	if json.Unmarshal(raw, &s) != nil {
		return ""
	}
	return s
}

func parseTranscriptTime(s string) int64 {
	s = strings.TrimSpace(s)
	if s == "" {
		return 0
	}
	if t, err := time.Parse(time.RFC3339Nano, s); err == nil {
		return t.UnixMilli()
	}
	if t, err := time.Parse("2006-01-02T15:04:05.999999999Z0700", s); err == nil {
		return t.UnixMilli()
	}
	return 0
}

// userInputBody extracts the words the user typed.
//
// Tagged records carry a <USER_REQUEST> body wrapped in a leading
// <CONTEXT_SUMMARY> and trailing <ADDITIONAL_METADATA> /
// <USER_SETTINGS_CHANGE> blocks; untagged ones are kept as trimmed text.
func userInputBody(content string) string {
	const open = "<USER_REQUEST>"
	if !strings.Contains(content, open) {
		return strings.TrimSpace(content)
	}
	body := extractUserRequestText(content)
	body = stripTranscriptBlock(body, "<CONTEXT_SUMMARY>", "</CONTEXT_SUMMARY>")
	body = stripTranscriptBlock(body, "<ADDITIONAL_METADATA>", "</ADDITIONAL_METADATA>")
	body = stripTranscriptBlock(body, "<USER_SETTINGS_CHANGE>", "</USER_SETTINGS_CHANGE>")
	return strings.TrimSpace(body)
}

// stripTranscriptBlock removes every open..close block, including repeats. An
// unterminated block is cut from its opening tag to the end: the host never
// closes a block it did not finish writing, and leaving the raw tag visible in
// a chat bubble would be worse than cutting it.
func stripTranscriptBlock(s, open, closeTag string) string {
	for {
		i := strings.Index(s, open)
		if i < 0 {
			return s
		}
		rest := s[i+len(open):]
		j := strings.Index(rest, closeTag)
		if j < 0 {
			return strings.TrimSpace(s[:i])
		}
		s = s[:i] + rest[j+len(closeTag):]
	}
}

// stripTranscriptBanners removes the tool-output header the host prepends.
//
// The header can repeat: a tool that internally ran two steps writes
// "Created At: .../Completed At: ..." twice in a row (measured on real data),
// so this strips every leading pair instead of exactly two lines.
func stripTranscriptBanners(s string) string {
	const created, completed = "Created At:", "Completed At:"
	for {
		rest := strings.TrimLeft(s, " \t")
		if !strings.HasPrefix(rest, created) {
			return s
		}
		if nl := strings.IndexByte(rest, '\n'); nl >= 0 {
			rest = rest[nl+1:]
		} else {
			return ""
		}
		rest = strings.TrimLeft(rest, " \t")
		if strings.HasPrefix(rest, completed) {
			if nl := strings.IndexByte(rest, '\n'); nl >= 0 {
				rest = rest[nl+1:]
			} else {
				return ""
			}
		}
		s = rest
	}
}

// unquoteToolArg decodes one tool argument value.
//
// A value that is a quoted JSON string is unquoted; a number, a bool, an
// object or a bare token is passed through as written. Unwrapping repeats
// while the string is itself wrapped in a matched pair of quotes, which is the
// doubly encoded shape the plan describes ("\"C:\\\\...\""): that shape does
// not occur in this machine's 27,678 calls, but leaving stray quotes and
// doubled backslashes in a path the phone renders would be a visible bug, so
// both shapes are handled here and both are tested.
func unquoteToolArg(raw json.RawMessage) string {
	v := strings.TrimSpace(string(raw))
	if v == "" || v == "null" {
		return ""
	}
	if v[0] != '"' {
		return v
	}
	var s string
	if json.Unmarshal(raw, &s) != nil {
		return v
	}
	for i := 0; i < 2 && len(s) >= 2 && s[0] == '"' && s[len(s)-1] == '"'; i++ {
		var inner string
		if json.Unmarshal([]byte(s), &inner) != nil {
			break
		}
		s = inner
	}
	return s
}

// toolKindOf maps a tool name to the four kinds the phone groups cards by,
// matching what an ACP tool_call reports for the same names.
func toolKindOf(name string) string {
	switch strings.ToLower(name) {
	case "read_file", "view_file", "list_dir", "read_board", "read_mcp_resource":
		return "read"
	case "edit_file", "write_file":
		return "edit"
	case "run_command", "run_terminal_cmd":
		return "execute"
	case "search_web", "fetch_url", "read_url":
		return "fetch"
	default:
		return "other"
	}
}

func toolStatusOf(status string) string {
	switch strings.ToUpper(strings.TrimSpace(status)) {
	case "DONE", "COMPLETED", "SUCCESS":
		return "completed"
	case "ERROR", "INVALID", "CANCELED", "CANCELLED", "FAILED":
		return "failed"
	case "RUNNING", "IN_PROGRESS", "PENDING":
		return "running"
	default:
		return ""
	}
}

func toolTitle(name string, args transcriptArgs, path string) string {
	base := ""
	if path != "" {
		base = filepath.Base(path)
	}
	switch strings.ToLower(name) {
	case "read_file", "view_file", "read_board":
		if base != "" {
			return "Read " + base
		}
	case "edit_file":
		if base != "" {
			return "Edit " + base
		}
	case "write_file":
		if base != "" {
			return "Write " + base
		}
	case "run_command", "run_terminal_cmd":
		cmd := args.Command
		if nl := strings.IndexByte(cmd, '\n'); nl >= 0 {
			cmd = cmd[:nl]
		}
		if cmd = strings.TrimSpace(cmd); cmd != "" {
			return truncate(cmd, 80)
		}
	}
	return name
}

// toolDiff builds the compact difference card for an edit, capped exactly like
// a live diff frame (diffPreviewBytes per side).
func toolDiff(args transcriptArgs, path string) *protocol.Diff {
	oldText, newText := args.Target, args.Replacement
	if oldText == "" && newText == "" && len(args.Edits) > 0 {
		// Multi-edit form: flatten to one before/after pair.
		olds := make([]string, 0, len(args.Edits))
		news := make([]string, 0, len(args.Edits))
		for _, e := range args.Edits {
			olds = append(olds, e.Target)
			news = append(news, e.Replacement)
		}
		oldText, newText = strings.Join(olds, "\n"), strings.Join(news, "\n")
	}
	if oldText == "" && newText == "" {
		return nil
	}
	d := &protocol.Diff{Path: path}
	var cutOld, cutNew bool
	d.OldText, cutOld = truncatePreview(oldText, diffPreviewBytes)
	d.NewText, cutNew = truncatePreview(newText, diffPreviewBytes)
	d.Truncated = cutOld || cutNew
	return d
}

// userImages collects pictures from both places the host records them: the
// record's media[] array and the "<ADDITIONAL_METADATA>" block of the text.
// Every candidate goes through the same containment validator.
func (r *transcriptReader) userImages(rec transcriptRow, content string) []string {
	var out []string
	seen := map[string]bool{}
	add := func(raw string) {
		rel, ok := safeBrainRel(raw, r.cid, r.brainDir)
		if !ok || seen[rel] {
			return
		}
		seen[rel] = true
		out = append(out, rel)
	}
	for _, m := range rec.Media {
		add(m.URI)
	}
	for _, p := range extractUploadedPaths(content) {
		add(p)
	}
	return out
}
