package acp

import (
	"os"
	"path/filepath"
	"testing"

	"agy-android/shared/protocol"
)

// A12: "继续" without a picture, then "继续" with one — the picture must
// land on the SECOND message only. This needs imageless transcript
// inputs in the ordered alignment; image-only entries guessed the first.
func TestUserImagesImagelessInputConsumesItsMessage(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", fakeCID)
	writeUploaded(t, brainDir, "pic.jpg")
	transcript := filepath.Join(brainDir, ".system_generated", "logs", "transcript.jsonl")
	if err := os.MkdirAll(filepath.Dir(transcript), 0o755); err != nil {
		t.Fatal(err)
	}
	body := transcriptLine(t, uploadedContent("继续")) +
		transcriptLine(t, uploadedContent("继续", ".user_uploaded/pic.jpg"))
	if err := os.WriteFile(transcript, []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}

	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir()})
	msgs := []protocol.Message{
		{ID: "u1", Role: protocol.RoleUser, Text: "继续", Seq: 1},
		{ID: "a1", Role: protocol.RoleAssistant, Text: "好的", Seq: 2},
		{ID: "u2", Role: protocol.RoleUser, Text: "继续", Seq: 3},
	}
	out := m.enrichUserImages(protocol.SourceDesktop, fakeCID, msgs)
	if len(out[0].Images) != 0 {
		t.Fatalf("first 继续 gained the second's picture: %v", out[0].Images)
	}
	if len(out[2].Images) != 1 || out[2].Images[0] != ".user_uploaded/pic.jpg" {
		t.Fatalf("second 继续 images = %v, want the pic", out[2].Images)
	}
}

// A12: a bridge turn's own picture must be enriched into the snapshot at
// endTurn — the fast path serves the snapshot without re-reading disk,
// so unenriched turn messages would lose their pictures until restart.
func TestEndTurnEnrichesSnapshotImages(t *testing.T) {
	gen := t.TempDir()
	brainDir := filepath.Join(gen, "antigravity", "brain", fakeCID)
	writeUploaded(t, brainDir, "shot.png")
	transcript := filepath.Join(brainDir, ".system_generated", "logs", "transcript.jsonl")
	if err := os.MkdirAll(filepath.Dir(transcript), 0o755); err != nil {
		t.Fatal(err)
	}
	// v1.3.1: the transcript is this session's timeline, so this fixture is
	// written the way the host writes it — each turn's records land BEFORE
	// that turn ends — and then the snapshot must be exactly the reader's
	// timeline, picture included.
	write := func(body string) {
		t.Helper()
		if err := os.WriteFile(transcript, []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir()})
	s := &sessionState{source: protocol.SourceDesktop, cid: fakeCID}

	write(transcriptLine(t, uploadedContent("继续")) + recordLine(t, plannerRecord(1, "", "好的")))
	b1 := NewBuilder(protocol.SourceDesktop, fakeCID, false, nil)
	b1.UserText("继续")
	b1.TextDelta("好的")
	m.endTurn(s, b1)

	write(transcriptLine(t, uploadedContent("继续")) + recordLine(t, plannerRecord(1, "", "好的")) +
		transcriptLine(t, uploadedContent("继续", ".user_uploaded/shot.png")) +
		recordLine(t, plannerRecord(3, "", "收到")))
	b2 := newBuilderAt(protocol.SourceDesktop, fakeCID, false, nil, s.histSeq)
	b2.UserText("继续")
	b2.TextDelta("收到")
	m.endTurn(s, b2)

	snap := s.snapshot()
	var users []protocol.Message
	for _, msg := range snap {
		if msg.Role == protocol.RoleUser {
			users = append(users, msg)
		}
	}
	if len(users) != 2 {
		t.Fatalf("snapshot user messages = %d, want 2: %+v", len(users), snap)
	}
	if len(users[0].Images) != 0 {
		t.Fatalf("first 继续 gained images in snapshot: %v", users[0].Images)
	}
	if len(users[1].Images) != 1 || users[1].Images[0] != ".user_uploaded/shot.png" {
		t.Fatalf("second 继续 snapshot images = %v", users[1].Images)
	}
}
