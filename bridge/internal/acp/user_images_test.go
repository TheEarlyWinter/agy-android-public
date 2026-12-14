package acp

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"agy-android/shared/protocol"
)

const userImagesCID = "12345678-1234-1234-1234-1234567890ab"

func writeUploaded(t *testing.T, brainDir, name string) {
	t.Helper()
	dir := filepath.Join(brainDir, ".user_uploaded")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, name), []byte("fake-image"), 0o644); err != nil {
		t.Fatal(err)
	}
}

func transcriptLine(t *testing.T, content string) string {
	t.Helper()
	b, err := json.Marshal(map[string]any{
		"type": "USER_INPUT", "content": content,
	})
	if err != nil {
		t.Fatal(err)
	}
	return string(b) + "\n"
}

func uploadedContent(text string, paths ...string) string {
	var b strings.Builder
	b.WriteString("<USER_REQUEST>")
	b.WriteString(text)
	b.WriteString("</USER_REQUEST>\n<ADDITIONAL_METADATA>\nThe user has uploaded 1 image(s):\n")
	for _, p := range paths {
		b.WriteString("- " + p + "\n")
	}
	b.WriteString("</ADDITIONAL_METADATA>")
	return b.String()
}

func scanEntries(t *testing.T, genDir, cid string, lines ...string) []protocol.Message {
	t.Helper()
	brainDir := filepath.Join(genDir, "antigravity", "brain", cid)
	transcript := filepath.Join(brainDir, ".system_generated", "logs", "transcript.jsonl")
	if err := os.MkdirAll(filepath.Dir(transcript), 0o755); err != nil {
		t.Fatal(err)
	}
	body := strings.Join(lines, "")
	if err := os.WriteFile(transcript, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
	m := NewManager(Options{GenDir: genDir, StateDir: t.TempDir()})
	msgs := []protocol.Message{
		{ID: "u1", Role: protocol.RoleUser, Text: "继续", Seq: 1},
		{ID: "a1", Role: protocol.RoleAssistant, Text: "好的", Seq: 2},
		{ID: "u2", Role: protocol.RoleUser, Text: "继续", Seq: 3},
		{ID: "u3", Role: protocol.RoleUser, Text: "换行\n匹配", Seq: 4},
		{ID: "u4", Role: protocol.RoleUser, Text: "", Seq: 5},
	}
	return m.enrichUserImages(protocol.SourceDesktop, cid, msgs)
}

func TestUserImagesMultiAndRepeatedShortTextOrder(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", userImagesCID)
	writeUploaded(t, brainDir, "one.jpg")
	writeUploaded(t, brainDir, "two.png")
	writeUploaded(t, brainDir, "three.webp")

	absOne := filepath.Join(brainDir, ".user_uploaded", "one.jpg")
	lines := []string{
		transcriptLine(t, uploadedContent("继续", absOne, `.user_uploaded/two.png`)),
		transcriptLine(t, uploadedContent("继续", ".user_uploaded/three.webp")),
	}
	msgs := scanEntries(t, gen, userImagesCID, lines...)
	if got := msgs[0].Images; len(got) != 2 || got[0] != ".user_uploaded/one.jpg" || got[1] != ".user_uploaded/two.png" {
		t.Fatalf("first 继续 images = %v", got)
	}
	if got := msgs[2].Images; len(got) != 1 || got[0] != ".user_uploaded/three.webp" {
		t.Fatalf("second 继续 images = %v (repeated short text must not cross-attach)", got)
	}
	if len(msgs[1].Images) != 0 {
		t.Fatalf("assistant message gained images: %v", msgs[1].Images)
	}
}

func TestUserImagesLongLineBeyond64KB(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", userImagesCID)
	writeUploaded(t, brainDir, "long.jpg")

	// One USER_INPUT line far past bufio.Scanner's default 64KB cap: filler
	// sits between </USER_REQUEST> and the metadata block.
	content := "<USER_REQUEST>继续</USER_REQUEST>" + strings.Repeat("x", 80*1024) +
		"\n<ADDITIONAL_METADATA>\nThe user has uploaded 1 image(s):\n- .user_uploaded/long.jpg\n</ADDITIONAL_METADATA>"
	msgs := scanEntries(t, gen, userImagesCID, transcriptLine(t, content))
	if got := msgs[0].Images; len(got) != 1 || got[0] != ".user_uploaded/long.jpg" {
		t.Fatalf("long-line images = %v", got)
	}
}

func TestUserImagesRejectEscapesAndMissing(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", userImagesCID)
	writeUploaded(t, brainDir, "ok.jpg")
	writeUploaded(t, brainDir, "note.txt")

	otherBrain := filepath.Join(gen, "antigravity", "brain", "87654321-1234-1234-1234-1234567890ab", ".user_uploaded")
	if err := os.MkdirAll(otherBrain, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(otherBrain, "stolen.jpg"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}

	lines := []string{
		transcriptLine(t, uploadedContent("继续",
			"..\\.user_uploaded\\ok.jpg",
			".user_uploaded/../ok.jpg",
			"C:\\outside\\.user_uploaded\\ok.jpg",
			filepath.Join(otherBrain, "stolen.jpg"),
			".user_uploaded/missing.jpg",
			".user_uploaded/note.txt",
			".user_uploaded/ok.jpg",
		)),
	}
	msgs := scanEntries(t, gen, userImagesCID, lines...)
	if got := msgs[0].Images; len(got) != 1 || got[0] != ".user_uploaded/ok.jpg" {
		t.Fatalf("filtered images = %v, want only the valid one", got)
	}
}

func TestUserImagesPureImageAndNormalizedMatch(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", userImagesCID)
	writeUploaded(t, brainDir, "pure.gif")
	writeUploaded(t, brainDir, "lines.jpeg")

	lines := []string{
		// Entry text uses CRLF; the replayed message uses LF.
		transcriptLine(t, uploadedContent("换行\r\n匹配", ".user_uploaded/lines.jpeg")),
		// Pure image: empty user request matches the next empty RoleUser.
		transcriptLine(t, uploadedContent("", ".user_uploaded/pure.gif")),
	}
	msgs := scanEntries(t, gen, userImagesCID, lines...)
	if got := msgs[3].Images; len(got) != 1 || got[0] != ".user_uploaded/lines.jpeg" {
		t.Fatalf("normalized-match images = %v", got)
	}
	if got := msgs[4].Images; len(got) != 1 || got[0] != ".user_uploaded/pure.gif" {
		t.Fatalf("pure-image images = %v", got)
	}
}

func TestUserImagesSymlinkRejected(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", userImagesCID)
	outside := filepath.Join(gen, "outside.jpg")
	if err := os.WriteFile(outside, []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	uploadDir := filepath.Join(brainDir, ".user_uploaded")
	if err := os.MkdirAll(uploadDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(uploadDir, "link.jpg")); err != nil {
		t.Skipf("symlink unavailable here: %v", err)
	}
	lines := []string{transcriptLine(t, uploadedContent("继续", ".user_uploaded/link.jpg"))}
	msgs := scanEntries(t, gen, userImagesCID, lines...)
	if len(msgs[0].Images) != 0 {
		t.Fatalf("symlinked image accepted: %v", msgs[0].Images)
	}
}

func TestUserImagesMissingTranscriptIsSilent(t *testing.T) {
	gen := t.TempDir()
	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir()})
	msgs := []protocol.Message{{ID: "u1", Role: protocol.RoleUser, Text: "继续", Seq: 1}}
	out := m.enrichUserImages(protocol.SourceDesktop, userImagesCID, msgs)
	if len(out) != 1 || len(out[0].Images) != 0 || out[0].Text != "继续" {
		t.Fatalf("missing transcript changed the timeline: %+v", out)
	}
}
