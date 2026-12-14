package acp

import (
	"bufio"
	"encoding/json"
	"os"
	"path"
	"path/filepath"
	"strings"

	"agy-android/shared/protocol"
)

// v1.1.1 user-uploaded pictures.
//
// The official `agy acp` session/load replay emits only text
// user_message_chunk frames: picture blocks are stripped. The pictures
// themselves are saved read-only under brain/<cid>/.user_uploaded/, and every
// transcript USER_INPUT lists them inside <ADDITIONAL_METADATA> ("The user
// has uploaded N image(s):" followed by "- <path>" lines). This file scans
// that transcript read-only, validates each listed path against the current
// session's .user_uploaded/ directory, and backfills RoleUser messages in
// order. It runs on a real replay (HistoryQuery load path,
// RefreshIfExternalChanged, attach) and at endTurn, so the hot snapshot
// the fast path serves is already enriched; the fast path itself never
// re-reads the file.

type userImageEntry struct {
	text   string
	images []string
}

var userImageExts = map[string]bool{
	".png": true, ".jpg": true, ".jpeg": true, ".webp": true, ".gif": true,
}

type transcriptUserInput struct {
	Type    string `json:"type"`
	Content string `json:"content"`
}

// enrichUserImages fills Message.Images on RoleUser messages from the
// transcript. Best-effort by design: any unreadable transcript leaves the
// timeline exactly as the replay produced it.
func (m *Manager) enrichUserImages(src protocol.Source, cid string, msgs []protocol.Message) []protocol.Message {
	if len(msgs) == 0 || !isUUID(cid) {
		return msgs
	}
	entries := scanUserImageEntries(m.transcriptPath(src, cid), m.brainDir(src, cid), cid)
	if len(entries) == 0 {
		return msgs
	}
	applyUserImageEntries(msgs, entries)
	return msgs
}

func (m *Manager) brainDir(src protocol.Source, cid string) string {
	return filepath.Join(m.opts.GenDir, src.DirName(), "brain", cid)
}

// scanUserImageEntries reads transcript.jsonl read-only with a bufio.Reader
// (ReadBytes, never the default 64KB bufio.Scanner) so a >64KB single line —
// common after /compact — cannot truncate the scan.
func scanUserImageEntries(transcriptPath, brainDir, cid string) []userImageEntry {
	f, err := os.Open(transcriptPath)
	if err != nil {
		return nil
	}
	defer f.Close()

	var entries []userImageEntry
	reader := bufio.NewReaderSize(f, 32*1024)
	for {
		line, err := reader.ReadBytes('\n')
		if len(line) > 0 {
			var rec transcriptUserInput
			if json.Unmarshal(line, &rec) == nil && rec.Type == "USER_INPUT" {
				if entry, ok := parseUserInputEntry(rec.Content, brainDir, cid); ok {
					entries = append(entries, entry)
				}
			}
		}
		if err != nil {
			break
		}
	}
	return entries
}

func parseUserInputEntry(content, brainDir, cid string) (userImageEntry, bool) {
	// Every USER_INPUT becomes an entry, imageless ones included
	// (audit A12): alignment is ordered consumption, so a text-only
	// "继续" must consume its own message before a later imaged "继续"
	// entry can attach to the right one. Image-only entries made the
	// imaged entry guess the FIRST same-text message.
	rawPaths := extractUploadedPaths(content)
	seen := map[string]bool{}
	var images []string
	for _, raw := range rawPaths {
		rel, ok := safeUserUploadedRel(raw, cid, brainDir)
		if !ok || seen[rel] {
			continue
		}
		seen[rel] = true
		images = append(images, rel)
	}
	return userImageEntry{text: extractUserRequestText(content), images: images}, true
}

// extractUserRequestText returns the <USER_REQUEST> body when tagged, else
// the full content (metadata stripping happens at match time as a fallback).
func extractUserRequestText(content string) string {
	const open, closeTag = "<USER_REQUEST>", "</USER_REQUEST>"
	i := strings.Index(content, open)
	if i < 0 {
		return content
	}
	rest := content[i+len(open):]
	if j := strings.Index(rest, closeTag); j >= 0 {
		return rest[:j]
	}
	return rest
}

// stripAdditionalMetadata removes every <ADDITIONAL_METADATA> block.
func stripAdditionalMetadata(s string) string {
	const open, closeTag = "<ADDITIONAL_METADATA>", "</ADDITIONAL_METADATA>"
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

// extractUploadedPaths lists the "- <path>" lines under "The user has
// uploaded" inside <ADDITIONAL_METADATA> (falling back to the whole content
// when the transcript ever writes the metadata unwrapped).
func extractUploadedPaths(content string) []string {
	blocks := additionalMetadataBlocks(content)
	if len(blocks) == 0 {
		blocks = []string{content}
	}
	var out []string
	for _, block := range blocks {
		idx := strings.Index(block, "The user has uploaded")
		if idx < 0 {
			continue
		}
		for _, line := range strings.Split(block[idx:], "\n") {
			line = strings.TrimSpace(strings.TrimSuffix(line, "\r"))
			if strings.HasPrefix(line, "- ") {
				if p := strings.TrimSpace(line[2:]); p != "" {
					out = append(out, p)
				}
			} else if line == "-" {
				continue
			}
		}
	}
	return out
}

func additionalMetadataBlocks(content string) []string {
	const open, closeTag = "<ADDITIONAL_METADATA>", "</ADDITIONAL_METADATA>"
	var blocks []string
	rest := content
	for {
		i := strings.Index(rest, open)
		if i < 0 {
			return blocks
		}
		rest = rest[i+len(open):]
		j := strings.Index(rest, closeTag)
		if j < 0 {
			blocks = append(blocks, rest)
			return blocks
		}
		blocks = append(blocks, rest[:j])
		rest = rest[j+len(closeTag):]
	}
}

// safeUserUploadedRel validates one listed upload path and returns its slash
// form relative to brain/<cid>/ (".user_uploaded/<file>"). It is the strict
// special case of safeBrainRel: the file must sit in this session's own
// .user_uploaded/ directory, exactly one level deep.
func safeUserUploadedRel(raw, cid, brainDir string) (string, bool) {
	cleaned, ok := safeBrainRel(raw, cid, brainDir)
	if !ok {
		return "", false
	}
	const prefix = ".user_uploaded/"
	if !strings.HasPrefix(cleaned, prefix) {
		return "", false
	}
	file := cleaned[len(prefix):]
	if file == "" || strings.Contains(file, "/") {
		return "", false // exactly brain/<cid>/.user_uploaded/<file>
	}
	return cleaned, true
}

// safeBrainRel validates one path that claims to live inside this session's
// brain/<cid>/ directory and returns its slash form relative to it.
//
// v1.3.1 widened it from ".user_uploaded/ only" to "anywhere inside
// brain/<cid>/": pictures reach the phone from two places — the metadata
// block of a USER_INPUT (always .user_uploaded/) and its media[] array,
// whose uri can also point at .system_generated/logs/media/ artifacts. Both
// must obey exactly the same containment rules, so there is one implementation
// and no second, weaker validator.
//
// Accepts an absolute path located under this session's brain directory (with
// either separator, with or without a file:// prefix) or a plain relative
// path; rejects "..", escapes to another session or outside brain/<cid>,
// unsupported extensions, reparse points, and files that do not exist as
// regular files.
func safeBrainRel(raw, cid, brainDir string) (string, bool) {
	p := strings.TrimSpace(raw)
	p = strings.Trim(p, "\"'`")
	p = strings.TrimSpace(p)
	if p == "" || strings.ContainsRune(p, 0) {
		return "", false
	}
	lower := strings.ToLower(p)
	if strings.HasPrefix(lower, "file://") {
		p = p[len("file://"):]
	}
	slash := strings.ReplaceAll(p, "\\", "/")

	lower = strings.ToLower(slash)
	brainMarker := "brain/" + strings.ToLower(cid) + "/"
	var rel string
	if i := strings.Index(lower, brainMarker); i >= 0 {
		rel = slash[i+len(brainMarker):]
	} else if strings.HasPrefix(slash, "/") || hasDrivePrefix(slash) {
		return "", false // absolute path outside this session's brain dir
	} else {
		rel = slash
	}
	if strings.HasPrefix(rel, "/") || hasDrivePrefix(rel) {
		return "", false
	}
	for _, seg := range strings.Split(rel, "/") {
		if seg == ".." {
			return "", false
		}
	}
	cleaned := path.Clean(rel)
	if cleaned == "." || cleaned == "" || strings.HasPrefix(cleaned, "../") {
		return "", false
	}
	if !userImageExts[strings.ToLower(path.Ext(cleaned))] {
		return "", false
	}

	// Reparse-point refusal, component by component below the session root
	// (a junction anywhere in the path must never smuggle outside files in),
	// then a stat confirming a regular file really exists.
	target := filepath.Join(brainDir, filepath.FromSlash(cleaned))
	if isUserImageReparsePoint(brainDir) {
		return "", false
	}
	cur := brainDir
	for _, seg := range strings.Split(cleaned, "/") {
		cur = filepath.Join(cur, seg)
		if isUserImageReparsePoint(cur) {
			return "", false
		}
	}
	relToBrain, err := filepath.Rel(brainDir, target)
	if err != nil || relToBrain == ".." || strings.HasPrefix(relToBrain, ".."+string(filepath.Separator)) {
		return "", false
	}
	info, err := os.Stat(target)
	if err != nil || !info.Mode().IsRegular() {
		return "", false
	}
	return cleaned, true
}

func hasDrivePrefix(s string) bool {
	return len(s) >= 2 && s[1] == ':' &&
		((s[0] >= 'a' && s[0] <= 'z') || (s[0] >= 'A' && s[0] <= 'Z'))
}

func normalizeUserText(s string) string {
	s = strings.ReplaceAll(s, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	return strings.TrimSpace(s)
}

// applyUserImageEntries backfills entries onto RoleUser messages in order.
// Matching is forward-only and consumes each message at most once (repeated
// short texts such as "继续" never cross-attach): first an exact TrimSpace
// match, then a newline-normalized match (also trying the entry text with
// its metadata block stripped). Empty-text entries match the next empty
// RoleUser message (the pure-image case).
func applyUserImageEntries(msgs []protocol.Message, entries []userImageEntry) {
	searchFrom := 0
	for _, entry := range entries {
		idx := findUserMessage(msgs, searchFrom, entry.text, func(candidate string) bool {
			return strings.TrimSpace(candidate) == strings.TrimSpace(entry.text) ||
				(entry.text != "" && strings.TrimSpace(candidate) == strings.TrimSpace(stripAdditionalMetadata(entry.text)))
		})
		if idx < 0 {
			normalized := normalizeUserText(entry.text)
			stripped := normalizeUserText(stripAdditionalMetadata(entry.text))
			if normalized != "" || stripped != "" {
				idx = findUserMessage(msgs, searchFrom, entry.text, func(candidate string) bool {
					n := normalizeUserText(candidate)
					return n == normalized || (stripped != "" && n == stripped)
				})
			}
		}
		if idx < 0 {
			continue
		}
		// Fresh slice per message: multiple entries never share backing.
		imgs := append([]string(nil), entry.images...)
		if len(msgs[idx].Images) == 0 {
			msgs[idx].Images = imgs
		} else {
			seen := map[string]bool{}
			for _, existing := range msgs[idx].Images {
				seen[existing] = true
			}
			for _, img := range imgs {
				if !seen[img] {
					msgs[idx].Images = append(msgs[idx].Images, img)
					seen[img] = true
				}
			}
		}
		searchFrom = idx + 1
	}
}

func findUserMessage(msgs []protocol.Message, from int, _ string, match func(string) bool) int {
	for i := from; i < len(msgs); i++ {
		if msgs[i].Role != protocol.RoleUser {
			continue
		}
		if match(msgs[i].Text) {
			return i
		}
	}
	return -1
}
