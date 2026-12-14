package artifacts

import (
	"os"
	"path/filepath"
	"testing"

	"agy-android/shared/protocol"
)

// v1.1.1: user-uploaded pictures live under the hidden .user_uploaded/
// directory. The gallery list keeps ignoring hidden directories, while the
// sandboxed Resolve still serves the file by its exact relative path (that
// is what lets chat bubbles show and open them).
func TestListIgnoresUserUploadedButResolveServesIt(t *testing.T) {
	gen := t.TempDir()
	s := New(gen)
	cid := "12345678-1234-1234-1234-1234567890ab"
	root := filepath.Join(gen, "antigravity", "brain", cid)
	uploadDir := filepath.Join(root, ".user_uploaded")
	if err := os.MkdirAll(uploadDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(uploadDir, "media_1.jpg"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "visible.png"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}

	list, err := s.List(protocol.SourceDesktop, cid)
	if err != nil {
		t.Fatal(err)
	}
	for _, art := range list.Artifacts {
		if art.RelPath == ".user_uploaded/media_1.jpg" {
			t.Fatalf("gallery list leaked .user_uploaded: %+v", list.Artifacts)
		}
	}
	if len(list.Artifacts) != 1 || list.Artifacts[0].RelPath != "visible.png" {
		t.Fatalf("list = %+v", list.Artifacts)
	}

	if _, _, err := s.Resolve(protocol.SourceDesktop, cid, ".user_uploaded/media_1.jpg"); err != nil {
		t.Fatalf("Resolve(.user_uploaded/...) = %v", err)
	}
}
