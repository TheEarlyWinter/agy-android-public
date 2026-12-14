// Package artifacts exposes the files a session produced under
// %USERPROFILE%\.gemini\<source>\brain\<cid>\.
//
// Everything here is read-only, and nothing outside that directory can be
// reached: the session id must be a UUID, the relative path is cleaned and then
// both the root and the target are resolved with EvalSymlinks before the
// prefix is compared. A symlink that points out of the brain directory is
// rejected exactly like "..".
package artifacts

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/jpeg"
	"image/png"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"

	"agy-android/shared/protocol"
)

// ErrNotFound is returned for an unknown session or file.
var ErrNotFound = errors.New("产物不存在")

// ErrUnsafePath is returned for anything that tries to leave brain/<cid>.
var ErrUnsafePath = errors.New("非法的产物路径")

// ErrNoThumb means this file cannot be scaled in memory; serve the original.
var ErrNoThumb = errors.New("该文件不支持缩略图")

var cidPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// ValidCID reports whether s is a canonical session UUID.
func ValidCID(s string) bool { return cidPattern.MatchString(s) }

var allowedExt = map[string]protocol.ArtifactKind{
	".md":   protocol.ArtifactText,
	".html": protocol.ArtifactHTML,
	".png":  protocol.ArtifactImage,
	".jpg":  protocol.ArtifactImage,
	".jpeg": protocol.ArtifactImage,
	".webp": protocol.ArtifactImage,
	".svg":  protocol.ArtifactImage,
	".gif":  protocol.ArtifactImage,
	".pdf":  protocol.ArtifactPDF,
	".txt":  protocol.ArtifactText,
	".json": protocol.ArtifactText,
}

// Store answers artifact queries for the two data sources.
type Store struct {
	genDir string // %USERPROFILE%\.gemini

	mu       sync.Mutex
	thumbs   map[string]thumbEntry
	thumbLRU []string // keys, oldest first; mirrors thumbs keys
	// thumbDir is the on-disk thumbnail cache (state/thumbs), "" disables it.
	thumbDir string
}

type thumbEntry struct {
	data []byte
	mime string
}

// Thumb cache bounds: 64 in memory, 128 MiB on disk (LRU by access time).
const (
	maxMemThumbs      = 64
	maxDiskThumbBytes = 128 << 20
)

// New returns a store rooted at the .gemini directory.
func New(genDir string) *Store {
	return &Store{genDir: genDir, thumbs: map[string]thumbEntry{}}
}

// SetThumbDir enables the disk thumbnail cache under dir (created lazily).
func (s *Store) SetThumbDir(dir string) {
	s.mu.Lock()
	s.thumbDir = dir
	s.mu.Unlock()
}

// BrainDir is <genDir>/antigravity/brain.
func (s *Store) BrainDir(source protocol.Source) string {
	return filepath.Join(s.genDir, source.DirName(), "brain")
}

// SessionDir is the brain directory of one session.
func (s *Store) SessionDir(source protocol.Source, cid string) (string, error) {
	if !ValidCID(cid) {
		return "", ErrUnsafePath
	}
	return filepath.Join(s.BrainDir(source), strings.ToLower(cid)), nil
}

type metadata struct {
	Title       string `json:"title"`
	Summary     string `json:"summary"`
	Description string `json:"description"`
	UpdatedAt   string `json:"updatedAt"`
	UserFacing  *bool  `json:"userFacing"`
}

// List scans one session's brain directory.
func (s *Store) List(source protocol.Source, cid string) (protocol.ArtifactList, error) {
	out := protocol.ArtifactList{Source: source, CID: cid, Artifacts: []protocol.Artifact{}}
	root, err := s.SessionDir(source, cid)
	if err != nil {
		return out, err
	}
	st, err := os.Stat(root)
	if err != nil || !st.IsDir() {
		return out, fmt.Errorf("%w: 会话 %s", ErrNotFound, cid)
	}

	walkErr := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return nil // unreadable subtree: skip, never fail the listing
		}
		name := d.Name()
		if d.IsDir() {
			if path != root && strings.HasPrefix(name, ".") {
				return fs.SkipDir
			}
			// WalkDir follows NTFS junctions (they look like directories), so
			// refuse to descend into anything that is a reparse point.
			if path != root && isReparsePoint(path) {
				return fs.SkipDir
			}
			return nil
		}
		if isReparsePoint(path) {
			return nil
		}
		if strings.HasPrefix(name, ".") || strings.HasSuffix(name, ".metadata.json") {
			return nil
		}
		kind, ok := allowedExt[strings.ToLower(filepath.Ext(name))]
		if !ok {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return nil
		}
		rel, err := filepath.Rel(root, path)
		if err != nil {
			return nil
		}
		art := protocol.Artifact{
			Name:      name,
			RelPath:   filepath.ToSlash(rel),
			Kind:      kind,
			Bytes:     info.Size(),
			UpdatedMs: info.ModTime().UnixMilli(),
		}
		if md, ok := readMetadata(path + ".metadata.json"); ok {
			art.Title = firstNonEmpty(md.Title, md.Summary, md.Description)
			art.Description = firstNonEmpty(md.Description, md.Summary)
			if md.UpdatedAt != "" {
				if t, err := parseRFC3339(md.UpdatedAt); err == nil {
					art.UpdatedMs = t.UnixMilli()
				}
			}
		}
		out.Artifacts = append(out.Artifacts, art)
		return nil
	})
	if walkErr != nil {
		return out, walkErr
	}
	sort.Slice(out.Artifacts, func(i, j int) bool {
		if out.Artifacts[i].UpdatedMs == out.Artifacts[j].UpdatedMs {
			return out.Artifacts[i].RelPath < out.Artifacts[j].RelPath
		}
		return out.Artifacts[i].UpdatedMs > out.Artifacts[j].UpdatedMs
	})
	return out, nil
}

// Resolve maps (source, cid, rel) to a real file inside the brain directory.
//
// The checks, in order:
//  1. cid is a UUID;
//  2. rel is relative, has no "..", no drive letter, no leading separator;
//  3. the joined path is cleaned;
//  4. both the session root and the target are EvalSymlinks'd and the target
//     must still be under the root;
//  5. the target must be a regular file.
func (s *Store) Resolve(source protocol.Source, cid, rel string) (string, os.FileInfo, error) {
	root, err := s.SessionDir(source, cid)
	if err != nil {
		return "", nil, err
	}
	if err := checkRel(rel); err != nil {
		return "", nil, err
	}
	target := filepath.Join(root, filepath.FromSlash(rel))
	if !within(root, target) {
		return "", nil, ErrUnsafePath
	}
	// No component below the session root may be a symlink or an NTFS
	// junction: EvalSymlinks alone does not resolve junctions on Windows.
	if hasReparsePoint(root, target) {
		return "", nil, ErrUnsafePath
	}

	realRoot, err := filepath.EvalSymlinks(root)
	if err != nil {
		return "", nil, fmt.Errorf("%w: %v", ErrNotFound, err)
	}
	realTarget, err := filepath.EvalSymlinks(target)
	if err != nil {
		return "", nil, fmt.Errorf("%w: %v", ErrNotFound, err)
	}
	if !within(realRoot, realTarget) {
		return "", nil, ErrUnsafePath
	}
	info, err := os.Stat(realTarget)
	if err != nil {
		return "", nil, fmt.Errorf("%w: %v", ErrNotFound, err)
	}
	if !info.Mode().IsRegular() {
		return "", nil, ErrUnsafePath
	}
	return realTarget, info, nil
}

// checkRel rejects anything that is not a plain relative path.
func checkRel(rel string) error {
	if rel == "" {
		return ErrUnsafePath
	}
	if strings.ContainsRune(rel, 0) {
		return ErrUnsafePath
	}
	normalized := strings.ReplaceAll(rel, "\\", "/")
	if strings.HasPrefix(normalized, "/") {
		return ErrUnsafePath
	}
	if len(normalized) >= 2 && normalized[1] == ':' {
		return ErrUnsafePath
	}
	for _, seg := range strings.Split(normalized, "/") {
		if seg == ".." {
			return ErrUnsafePath
		}
	}
	if cleaned := filepath.Clean(filepath.FromSlash(normalized)); cleaned == ".." ||
		strings.HasPrefix(cleaned, ".."+string(filepath.Separator)) {
		return ErrUnsafePath
	}
	return nil
}

// hasReparsePoint walks every component from root down to target and reports
// whether any of them is a symlink / junction / mount point.
func hasReparsePoint(root, target string) bool {
	rel, err := filepath.Rel(root, target)
	if err != nil {
		return true
	}
	if isReparsePoint(root) {
		return true
	}
	current := root
	for _, part := range strings.Split(rel, string(filepath.Separator)) {
		if part == "" || part == "." {
			continue
		}
		current = filepath.Join(current, part)
		if isReparsePoint(current) {
			return true
		}
	}
	return false
}

// within reports whether child is root itself or lives under it.
func within(root, child string) bool {
	r := filepath.Clean(root)
	c := filepath.Clean(child)
	if r == c {
		return true
	}
	return strings.HasPrefix(c, r+string(filepath.Separator))
}

// Thumb scales a PNG/JPEG to the requested width in memory and caches the
// result. Anything else (SVG, GIF, WebP, PDF, text) reports ErrNoThumb so the
// caller streams the original.
func (s *Store) Thumb(source protocol.Source, cid, rel string, width int) ([]byte, string, error) {
	if width <= 0 || width > 2048 {
		return nil, "", ErrNoThumb
	}
	path, info, err := s.Resolve(source, cid, rel)
	if err != nil {
		return nil, "", err
	}
	key := fmt.Sprintf("%s|%s|%d|%d|%d", cid, rel, info.ModTime().UnixNano(), info.Size(), width)
	s.mu.Lock()
	if e, ok := s.thumbs[key]; ok {
		s.touchLocked(key)
		s.mu.Unlock()
		return e.data, e.mime, nil
	}
	dir := s.thumbDir
	s.mu.Unlock()

	// Disk tier: a hit refreshes the file's mtime (that is the LRU clock)
	// and re-seeds the memory tier.
	diskPath := ""
	if dir != "" {
		diskPath = filepath.Join(dir, thumbKeyHash(key)+".jpg")
		if data, err := os.ReadFile(diskPath); err == nil {
			now := time.Now()
			_ = os.Chtimes(diskPath, now, now)
			s.mu.Lock()
			s.putLocked(key, thumbEntry{data: data, mime: "image/jpeg"})
			s.mu.Unlock()
			return data, "image/jpeg", nil
		}
	}

	f, err := os.Open(path)
	if err != nil {
		return nil, "", err
	}
	defer f.Close()

	var img image.Image
	switch strings.ToLower(filepath.Ext(path)) {
	case ".png":
		img, err = png.Decode(f)
	case ".jpg", ".jpeg":
		img, err = jpeg.Decode(f)
	default:
		return nil, "", ErrNoThumb
	}
	if err != nil {
		return nil, "", ErrNoThumb
	}

	// Every thumbnail is a light JPEG Q75 now, whatever it came from: the
	// phone's gallery decodes one format fast, and a PNG preview of a
	// screenshot is several times the bytes for no visible gain.
	scaled := scaleToWidth(img, width)
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, scaled, &jpeg.Options{Quality: 75}); err != nil {
		return nil, "", err
	}
	data := buf.Bytes()

	s.mu.Lock()
	s.putLocked(key, thumbEntry{data: data, mime: "image/jpeg"})
	s.mu.Unlock()
	if diskPath != "" {
		s.writeThumbDisk(diskPath, data)
	}
	return data, "image/jpeg", nil
}

func thumbKeyHash(key string) string {
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:])
}

// touchLocked marks key most-recently-used. Caller holds s.mu.
func (s *Store) touchLocked(key string) {
	for i, k := range s.thumbLRU {
		if k == key {
			s.thumbLRU = append(s.thumbLRU[:i], s.thumbLRU[i+1:]...)
			break
		}
	}
	s.thumbLRU = append(s.thumbLRU, key)
}

// putLocked inserts into the memory tier, evicting oldest past the cap.
func (s *Store) putLocked(key string, e thumbEntry) {
	if s.thumbs == nil {
		s.thumbs = map[string]thumbEntry{}
	}
	if _, exists := s.thumbs[key]; exists {
		s.thumbs[key] = e
		s.touchLocked(key)
		return
	}
	s.thumbs[key] = e
	s.thumbLRU = append(s.thumbLRU, key)
	for len(s.thumbs) > maxMemThumbs && len(s.thumbLRU) > 0 {
		oldest := s.thumbLRU[0]
		s.thumbLRU = s.thumbLRU[1:]
		delete(s.thumbs, oldest)
	}
}

// writeThumbDisk persists one thumbnail (tmp + rename) and evicts the
// oldest files until the directory is back under the byte cap.
func (s *Store) writeThumbDisk(path string, data []byte) {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return
	}
	s.evictThumbDisk(filepath.Dir(path))
}

func (s *Store) evictThumbDisk(dir string) {
	ents, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	type file struct {
		path string
		size int64
		mod  time.Time
	}
	var files []file
	var total int64
	for _, e := range ents {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".jpg") {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		p := filepath.Join(dir, e.Name())
		files = append(files, file{p, info.Size(), info.ModTime()})
		total += info.Size()
	}
	sort.Slice(files, func(i, j int) bool { return files[i].mod.Before(files[j].mod) })
	for _, f := range files {
		if total <= maxDiskThumbBytes {
			break
		}
		if err := os.Remove(f.path); err == nil {
			total -= f.size
		}
	}
}

// scaleToWidth keeps the aspect ratio and never enlarges.
func scaleToWidth(src image.Image, width int) image.Image {
	b := src.Bounds()
	sw, sh := b.Dx(), b.Dy()
	if sw <= 0 || sh <= 0 {
		return src
	}
	if sw <= width {
		return src
	}
	height := int(float64(sh) * float64(width) / float64(sw))
	if height < 1 {
		height = 1
	}
	dst := image.NewRGBA(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		fy := (float64(y) + 0.5) * float64(sh) / float64(height)
		y0 := int(fy)
		if y0 >= sh {
			y0 = sh - 1
		}
		y1 := y0 + 1
		if y1 >= sh {
			y1 = sh - 1
		}
		wy := fy - float64(y0)
		for x := 0; x < width; x++ {
			fx := (float64(x) + 0.5) * float64(sw) / float64(width)
			x0 := int(fx)
			if x0 >= sw {
				x0 = sw - 1
			}
			x1 := x0 + 1
			if x1 >= sw {
				x1 = sw - 1
			}
			wx := fx - float64(x0)

			r00, g00, b00, a00 := src.At(b.Min.X+x0, b.Min.Y+y0).RGBA()
			r10, g10, b10, a10 := src.At(b.Min.X+x1, b.Min.Y+y0).RGBA()
			r01, g01, b01, a01 := src.At(b.Min.X+x0, b.Min.Y+y1).RGBA()
			r11, g11, b11, a11 := src.At(b.Min.X+x1, b.Min.Y+y1).RGBA()

			blend := func(c00, c10, c01, c11 uint32) uint16 {
				top := float64(c00)*(1-wx) + float64(c10)*wx
				bot := float64(c01)*(1-wx) + float64(c11)*wx
				return uint16(top*(1-wy) + bot*wy)
			}
			i := dst.PixOffset(x, y)
			dst.Pix[i+0] = uint8(blend(r00, r10, r01, r11) >> 8)
			dst.Pix[i+1] = uint8(blend(g00, g10, g01, g11) >> 8)
			dst.Pix[i+2] = uint8(blend(b00, b10, b01, b11) >> 8)
			dst.Pix[i+3] = uint8(blend(a00, a10, a01, a11) >> 8)
		}
	}
	return dst
}

func readMetadata(path string) (metadata, bool) {
	b, err := os.ReadFile(path)
	if err != nil {
		return metadata{}, false
	}
	var md metadata
	if json.Unmarshal(b, &md) != nil {
		return metadata{}, false
	}
	return md, true
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return v
		}
	}
	return ""
}

func parseRFC3339(s string) (time.Time, error) {
	var err error
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		var t time.Time
		if t, err = time.Parse(layout, s); err == nil {
			return t, nil
		}
	}
	return time.Time{}, err
}
