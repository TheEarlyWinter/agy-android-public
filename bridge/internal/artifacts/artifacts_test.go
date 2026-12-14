package artifacts

import (
	"bytes"
	"encoding/json"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"agy-android/shared/protocol"
)

const testCID = "11111111-2222-4333-8444-555555555555"
const otherCID = "22222222-3333-4444-8555-666666666666"

type fixture struct {
	store *Store
	gen   string
	root  string
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	gen := t.TempDir()
	root := filepath.Join(gen, "antigravity", "brain", testCID)
	if err := os.MkdirAll(filepath.Join(root, "scratch"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(root, ".system_generated", "logs"), 0o755); err != nil {
		t.Fatal(err)
	}
	write := func(rel string, data []byte) {
		full := filepath.Join(root, rel)
		if err := os.MkdirAll(filepath.Dir(full), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(full, data, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	write("plan.md", []byte("# 方案\n"))
	write("plan.md.metadata.json", []byte(`{"summary":"施工方案","updatedAt":"2026-12-08T17:50:04.9Z","userFacing":true}`))
	write("shot.png", pngBytes(t, 800, 400, color.RGBA{200, 40, 90, 255}))
	write("page.html", []byte("<html><body>hi</body></html>"))
	write("notes.txt", []byte("hello"))
	write("data.json", []byte(`{"a":1}`))
	write("doc.pdf", []byte("%PDF-1.4 fake"))
	write("skip.bin", []byte{0, 1, 2})
	write(".hidden.md", []byte("# hidden"))
	write("scratch/inside.md", []byte("# scratch file"))
	// A session that must not be reachable from testCID.
	other := filepath.Join(gen, "antigravity", "brain", otherCID)
	if err := os.MkdirAll(other, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(other, "secret.md"), []byte("secret"), 0o644); err != nil {
		t.Fatal(err)
	}
	return &fixture{store: New(gen), gen: gen, root: root}
}

func pngBytes(t *testing.T, w, h int, c color.RGBA) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.Set(x, y, c)
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestListWhitelistAndMetadata(t *testing.T) {
	f := newFixture(t)
	list, err := f.store.List(protocol.SourceDesktop, testCID)
	if err != nil {
		t.Fatalf("List: %v", err)
	}
	got := map[string]protocol.Artifact{}
	for _, a := range list.Artifacts {
		got[a.RelPath] = a
	}
	for _, want := range []string{"plan.md", "shot.png", "page.html", "notes.txt", "data.json", "doc.pdf", "scratch/inside.md"} {
		if _, ok := got[want]; !ok {
			t.Errorf("missing artifact %q (got %v)", want, keys(got))
		}
	}
	for _, banned := range []string{"skip.bin", ".hidden.md", "plan.md.metadata.json"} {
		if _, ok := got[banned]; ok {
			t.Errorf("%q must not be listed", banned)
		}
	}
	md := got["plan.md"]
	if md.Title != "施工方案" {
		t.Errorf("metadata title = %q", md.Title)
	}
	if md.Kind != protocol.ArtifactText || got["shot.png"].Kind != protocol.ArtifactImage ||
		got["page.html"].Kind != protocol.ArtifactHTML || got["doc.pdf"].Kind != protocol.ArtifactPDF {
		t.Error("artifact kinds are wrong")
	}
	if md.UpdatedMs == 0 {
		t.Error("metadata updatedAt not applied")
	}
}

func keys(m map[string]protocol.Artifact) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}

func TestListRejectsBadCID(t *testing.T) {
	f := newFixture(t)
	for _, cid := range []string{"", "..", "11111111", "11111111-2222-4333-8444-55555555555", "zzzz1111-2222-4333-8444-555555555555"} {
		if _, err := f.store.List(protocol.SourceDesktop, cid); !errors.Is(err, ErrUnsafePath) {
			t.Errorf("cid %q: got %v, want ErrUnsafePath", cid, err)
		}
	}
}

func TestPathTraversalIsRejected(t *testing.T) {
	f := newFixture(t)
	cases := []string{
		"../" + otherCID + "/secret.md",
		"scratch/../../" + otherCID + "/secret.md",
		"..",
		`..\..\..\windows\win.ini`,
		`C:\Windows\win.ini`,
		`c:/Windows/win.ini`,
		"/etc/passwd",
		"//server/share/x.md",
		"",
		".",
		"scratch/../../",
	}
	for _, rel := range cases {
		if _, _, err := f.store.Resolve(protocol.SourceDesktop, testCID, rel); !errors.Is(err, ErrUnsafePath) {
			t.Errorf("rel %q: got %v, want ErrUnsafePath", rel, err)
		}
	}
	// Sanity: the honest path works and stays inside the brain dir.
	p, _, err := f.store.Resolve(protocol.SourceDesktop, testCID, "scratch/inside.md")
	if err != nil {
		t.Fatalf("legit path rejected: %v", err)
	}
	if !strings.HasPrefix(p, f.root) {
		t.Fatalf("resolved outside root: %s", p)
	}
}

func TestSymlinkEscapeIsRejected(t *testing.T) {
	f := newFixture(t)
	outsideDir := t.TempDir()
	outside := filepath.Join(outsideDir, "secret.txt")
	if err := os.WriteFile(outside, []byte("outside secret"), 0o644); err != nil {
		t.Fatal(err)
	}

	// A file symlink is the direct case. Creating one needs
	// SeCreateSymbolicLinkPrivilege or Developer Mode on Windows.
	link := filepath.Join(f.root, "escape.txt")
	if err := os.Symlink(outside, link); err == nil {
		if _, _, err := f.store.Resolve(protocol.SourceDesktop, testCID, "escape.txt"); !errors.Is(err, ErrUnsafePath) {
			t.Fatalf("symlink escape: got %v, want ErrUnsafePath", err)
		}
	} else {
		t.Logf("文件符号链接不可用（%v），改用目录链接", err)
	}

	// A directory link always works on Windows via a junction (`mklink /J`),
	// which needs no privilege; elsewhere a plain symlink does.
	dirLink := filepath.Join(f.root, "escapedir")
	made := os.Symlink(outsideDir, dirLink) == nil
	if !made && runtime.GOOS == "windows" {
		cmd := exec.Command("cmd", "/c", "mklink", "/J", dirLink, outsideDir)
		if out, err := cmd.CombinedOutput(); err == nil {
			made = true
		} else {
			t.Logf("mklink /J failed: %v %s", err, out)
		}
	}
	if !made {
		t.Skip("这台机器既不能建符号链接也不能建目录联接，跳过该用例")
	}
	if _, _, err := f.store.Resolve(protocol.SourceDesktop, testCID, "escapedir/secret.txt"); !errors.Is(err, ErrUnsafePath) {
		t.Fatalf("symlink dir escape: got %v, want ErrUnsafePath", err)
	}
	if _, _, err := f.store.Resolve(protocol.SourceDesktop, testCID, "escapedir"); !errors.Is(err, ErrUnsafePath) {
		t.Fatalf("linking the directory itself: got %v, want ErrUnsafePath", err)
	}
}

func TestThumbnailScalesPNG(t *testing.T) {
	f := newFixture(t)
	data, mimeType, err := f.store.Thumb(protocol.SourceDesktop, testCID, "shot.png", 360)
	if err != nil {
		t.Fatalf("Thumb: %v", err)
	}
	if mimeType != "image/jpeg" {
		t.Fatalf("mime = %s, want the phase-5 JPEG Q75 thumb", mimeType)
	}
	img, err := jpeg.Decode(bytes.NewReader(data))
	if err != nil {
		t.Fatalf("thumbnail is not a JPEG: %v", err)
	}
	if got := img.Bounds().Dx(); got != 360 {
		t.Fatalf("thumbnail width = %d, want 360", got)
	}
	if got := img.Bounds().Dy(); got != 180 {
		t.Fatalf("thumbnail height = %d, want 180 (aspect kept)", got)
	}
	// Second call must hit the cache and return identical bytes.
	again, _, err := f.store.Thumb(protocol.SourceDesktop, testCID, "shot.png", 360)
	if err != nil || !bytes.Equal(data, again) {
		t.Fatalf("cached thumbnail differs: %v", err)
	}
}

// The disk tier serves a thumbnail to a fresh store over the same state
// directory without re-decoding the source.
func TestThumbnailDiskTier(t *testing.T) {
	f := newFixture(t)
	dir := t.TempDir()
	f.store.SetThumbDir(dir)
	data, _, err := f.store.Thumb(protocol.SourceDesktop, testCID, "shot.png", 360)
	if err != nil {
		t.Fatalf("Thumb: %v", err)
	}
	ents, err := os.ReadDir(dir)
	if err != nil || len(ents) == 0 {
		t.Fatalf("disk tier wrote nothing: %v %v", ents, err)
	}
	fresh := New(f.gen)
	fresh.SetThumbDir(dir)
	again, mime, err := fresh.Thumb(protocol.SourceDesktop, testCID, "shot.png", 360)
	if err != nil {
		t.Fatalf("disk Thumb: %v", err)
	}
	if mime != "image/jpeg" || !bytes.Equal(data, again) {
		t.Fatalf("disk tier returned different bytes (mime %s)", mime)
	}
}

func TestThumbnailFallsBackForNonDecodable(t *testing.T) {
	f := newFixture(t)
	for _, rel := range []string{"page.html", "notes.txt", "doc.pdf"} {
		if _, _, err := f.store.Thumb(protocol.SourceDesktop, testCID, rel, 360); !errors.Is(err, ErrNoThumb) {
			t.Errorf("%s: got %v, want ErrNoThumb", rel, err)
		}
	}
}

func TestMetadataIsPlainJSON(t *testing.T) {
	f := newFixture(t)
	b, err := os.ReadFile(filepath.Join(f.root, "plan.md.metadata.json"))
	if err != nil {
		t.Fatal(err)
	}
	var md metadata
	if err := json.Unmarshal(b, &md); err != nil {
		t.Fatal(err)
	}
	if md.Summary == "" {
		t.Fatal("metadata parse failed")
	}
	if md.UserFacing == nil || !*md.UserFacing {
		t.Fatal("userFacing not parsed")
	}
}
