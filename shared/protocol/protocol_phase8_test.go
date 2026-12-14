package protocol

import (
	"encoding/json"
	"strings"
	"testing"
)

// Phase 8 wire additions are pure appends: old frames must keep decoding,
// new fields must round-trip, and empty new fields stay off the wire so an
// old phone never sees keys it cannot name.
func TestPhase8FrameFieldsRoundTrip(t *testing.T) {
	cf := ClientFrame{Type: ClientUnsubscribe, Source: SourceDesktop, CID: "c1", Force: true}
	b, err := json.Marshal(cf)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"unsubscribe"`) || !strings.Contains(string(b), `"force":true`) {
		t.Fatalf("client frame = %s", b)
	}
	var back ClientFrame
	if err := json.Unmarshal(b, &back); err != nil || !back.Force || back.Type != ClientUnsubscribe {
		t.Fatalf("round trip = %+v err=%v", back, err)
	}

	sf := ServerFrame{
		Type: ServerHistorySync, Source: SourceDesktop, CID: "c2",
		Messages:        []Message{{ID: "m1", Role: RoleAssistant, Text: "新回复", Seq: 9}},
		TotalSeq:        9,
		LastAssistantAt: 1234,
		UpdatedMs:       2000,
		Truncated:       true,
	}
	b, _ = json.Marshal(sf)
	for _, want := range []string{`"history_sync"`, `"messages"`, `"totalSeq":9`, `"lastAssistantAt":1234`, `"updatedMs":2000`, `"truncated":true`} {
		if !strings.Contains(string(b), want) {
			t.Fatalf("server frame missing %s: %s", want, b)
		}
	}
	var sback ServerFrame
	if err := json.Unmarshal(b, &sback); err != nil || len(sback.Messages) != 1 || sback.Messages[0].Seq != 9 || !sback.Truncated {
		t.Fatalf("server round trip = %+v err=%v", sback, err)
	}

	busy := ServerFrame{Type: ServerExternalBusy, Source: SourceDesktop, CID: "c3", Text: "原稿", Error: "电脑端刚刚有新输出，已同步最新回复；确认继续发送吗？"}
	b, _ = json.Marshal(busy)
	if !strings.Contains(string(b), `"external_busy"`) || !strings.Contains(string(b), `"text":"原稿"`) {
		t.Fatalf("busy frame = %s", b)
	}
	dirty := ServerFrame{Type: ServerSessionsDirty, Source: SourceDesktop, CID: "c4", UpdatedMs: 42, LastAssistantAt: 7}
	b, _ = json.Marshal(dirty)
	if !strings.Contains(string(b), `"sessions_dirty"`) || !strings.Contains(string(b), `"updatedMs":42`) {
		t.Fatalf("dirty frame = %s", b)
	}
}

func TestPhase8OldFramesStayClean(t *testing.T) {
	// A legacy prompt frame (no force key anywhere) must not grow one.
	b, _ := json.Marshal(ClientFrame{Type: ClientPrompt, Source: SourceDesktop, CID: "c1", Text: "hi"})
	if strings.Contains(string(b), "force") {
		t.Fatalf("legacy prompt grew a force key: %s", b)
	}
	// A legacy text_delta must not carry the new keys.
	b, _ = json.Marshal(ServerFrame{Type: ServerTextDelta, Source: SourceDesktop, CID: "c1", Delta: "x"})
	for _, banned := range []string{"messages", "totalSeq", "truncated", `"text"`} {
		if strings.Contains(string(b), banned) {
			t.Fatalf("legacy frame grew %s: %s", banned, b)
		}
	}
	// Unknown (newer-bridge) keys are ignored by this build, as before.
	var f ServerFrame
	if err := json.Unmarshal([]byte(`{"type":"future_frame","cid":"c1","brand_new":1}`), &f); err != nil {
		t.Fatalf("unknown frame rejected: %v", err)
	}
}
