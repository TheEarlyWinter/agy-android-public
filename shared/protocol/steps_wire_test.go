package protocol

// The checklist is a pure addition to three payloads. These tests pin the
// bytes: present when there is a list, absent (not null, not []) when there is
// not — that is what lets an older phone keep decoding every frame unchanged.

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestStepsWireShape(t *testing.T) {
	steps := []TodoStep{
		{Title: "确认需求", Status: StepDone},
		{Title: "写代码", Status: StepInProgress},
	}

	// HistoryResponse
	h, err := json.Marshal(HistoryResponse{Source: SourceDesktop, CID: "c", Messages: []Message{}, Steps: steps})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(h), `"steps":[{"title":"确认需求","status":"done"}`) {
		t.Fatalf("history steps shape = %s", h)
	}

	// ServerFrame
	f, err := json.Marshal(ServerFrame{Type: ServerStepsUpdate, Source: SourceDesktop, CID: "c", Steps: steps})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(f), `"type":"steps_update"`) || !strings.Contains(string(f), `"steps":`) {
		t.Fatalf("frame shape = %s", f)
	}
}

func TestStepsAbsentKeepsPayloadsByteIdentical(t *testing.T) {
	h, err := json.Marshal(HistoryResponse{Source: SourceDesktop, CID: "c", Messages: []Message{}})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(h), "steps") {
		t.Fatalf("empty history leaked a steps key: %s", h)
	}

	f, err := json.Marshal(ServerFrame{Type: ServerTurnDone, Source: SourceDesktop, CID: "c"})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(f), "steps") {
		t.Fatalf("frame without a checklist leaked a steps key: %s", f)
	}
}

// TestUnknownStepStatusIsPending pins the rendering rule the phone applies to a
// status this protocol does not define.
func TestUnknownStepStatusIsPending(t *testing.T) {
	for _, s := range []string{StepPending, StepInProgress, StepDone, StepSkipped, StepFailed} {
		if StepStatusRendersAsPending(s) {
			t.Fatalf("known status %q flagged as pending", s)
		}
	}
	for _, s := range []string{"", "BLOCKED", "waiting_on_user", "PENDING"} {
		if !StepStatusRendersAsPending(s) {
			t.Fatalf("unknown status %q not flagged as pending", s)
		}
	}
}
