package protocol

import (
	"encoding/json"
	"strings"
	"testing"
)

// Phase 11 (v1.3.1) adds exactly one field to each of two existing payloads:
// timeline_version on HistoryResponse and on ServerFrame. Both are pure
// appends — an old phone must decode them harmlessly, a new phone must read
// them back, and an old bridge that never sends them must decode to 0 rather
// than an error.

func TestTimelineVersionOmittedWhenZero(t *testing.T) {
	b, err := json.Marshal(HistoryResponse{Source: SourceDesktop, CID: "c1", Messages: []Message{}})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(b), "timeline_version") {
		t.Fatalf("legacy response grew a timeline_version key: %s", b)
	}
	b, err = json.Marshal(ServerFrame{Type: ServerHistorySync, CID: "c1"})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(b), "timeline_version") {
		t.Fatalf("legacy frame grew a timeline_version key: %s", b)
	}
}

func TestTimelineVersionRoundTrips(t *testing.T) {
	resp := HistoryResponse{
		Source: SourceDesktop, CID: "c1", Running: true, TotalSeq: 7,
		TimelineVersion: TimelineVersionTranscript,
		Messages:        []Message{{ID: "m1", Role: RoleAssistant, Text: "hi", Seq: 7}},
	}
	b, err := json.Marshal(resp)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"timeline_version":2`) {
		t.Fatalf("history response lost timeline_version: %s", b)
	}
	var back HistoryResponse
	if err := json.Unmarshal(b, &back); err != nil {
		t.Fatal(err)
	}
	if back.TimelineVersion != TimelineVersionTranscript || back.TotalSeq != 7 || !back.Running {
		t.Fatalf("round trip = %+v", back)
	}

	f := ServerFrame{Type: ServerHistorySync, CID: "c1", TotalSeq: 7, TimelineVersion: TimelineVersionTranscript}
	b, err = json.Marshal(f)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"timeline_version":2`) {
		t.Fatalf("history_sync frame lost timeline_version: %s", b)
	}
	var fback ServerFrame
	if err := json.Unmarshal(b, &fback); err != nil {
		t.Fatal(err)
	}
	if fback.TimelineVersion != TimelineVersionTranscript || fback.TotalSeq != 7 {
		t.Fatalf("frame round trip = %+v", fback)
	}
}

// A frame written by the previous bridge (no timeline_version) must decode
// into the new struct with a zero version and every other field intact: that
// zero is what tells the phone "this came from the legacy replay".
func TestTimelineVersionAbsentDecodesAsZero(t *testing.T) {
	old := `{"source":"cli","cid":"c1","messages":[{"id":"m1","role":"assistant","text":"x","seq":3}],"running":false,"total_seq":3}`
	var resp HistoryResponse
	if err := json.Unmarshal([]byte(old), &resp); err != nil {
		t.Fatalf("legacy history body rejected: %v", err)
	}
	if resp.TimelineVersion != 0 {
		t.Fatalf("absent version decoded as %d, want 0", resp.TimelineVersion)
	}
	if len(resp.Messages) != 1 || resp.TotalSeq != 3 {
		t.Fatalf("legacy body mangled: %+v", resp)
	}

	oldFrame := `{"type":"history_sync","cid":"c1","messages":[{"id":"m2","role":"assistant","text":"y","seq":4}],"totalSeq":4}`
	var f ServerFrame
	if err := json.Unmarshal([]byte(oldFrame), &f); err != nil {
		t.Fatalf("legacy frame rejected: %v", err)
	}
	if f.TimelineVersion != 0 || f.TotalSeq != 4 || len(f.Messages) != 1 {
		t.Fatalf("legacy frame mangled: %+v", f)
	}
}

// Unknown fields sent by a future bridge must not break an older decoder —
// the same guarantee this phase relies on in the other direction.
func TestUnknownTimelineFieldsIgnored(t *testing.T) {
	body := `{"source":"cli","cid":"c1","messages":[],"total_seq":0,"timeline_version":2,"future_field":{"a":1}}`
	var resp HistoryResponse
	if err := json.Unmarshal([]byte(body), &resp); err != nil {
		t.Fatalf("forward-compatible decode failed: %v", err)
	}
	if resp.TimelineVersion != TimelineVersionTranscript {
		t.Fatalf("version = %d", resp.TimelineVersion)
	}
}
