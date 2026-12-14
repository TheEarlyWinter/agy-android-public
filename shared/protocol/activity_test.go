package protocol

import (
	"encoding/json"
	"strings"
	"testing"
)

// Phase 10, step 10.1: the phone's home inbox is one JSON document. The three
// collections must always be arrays on the wire — a null would force every
// client to special-case "nothing to do" — and the field names are frozen
// because the app parses them verbatim.

func TestActivityResponseEmptyCollectionsAreArrays(t *testing.T) {
	// A zero value that never went through Normalize: MarshalJSON is the
	// backstop, so even this encodes [].
	b, err := json.Marshal(ActivityResponse{ServerNowMs: 42})
	if err != nil {
		t.Fatal(err)
	}
	s := string(b)
	for _, want := range []string{`"permissions":[]`, `"questions":[]`, `"running":[]`, `"serverNowMs":42`} {
		if !strings.Contains(s, want) {
			t.Fatalf("missing %s in %s", want, s)
		}
	}
	if strings.Contains(s, "null") {
		t.Fatalf("null leaked into the activity body: %s", s)
	}

	// Normalize on a nil-slice value is the explicit path the handler uses.
	var resp ActivityResponse
	resp.Normalize()
	if resp.Permissions == nil || resp.Questions == nil || resp.Running == nil {
		t.Fatal("Normalize left a nil slice behind")
	}
	if len(resp.Permissions) != 0 || len(resp.Questions) != 0 || len(resp.Running) != 0 {
		t.Fatal("Normalize invented entries")
	}
}

func TestActivityResponseWireShape(t *testing.T) {
	resp := ActivityResponse{
		Permissions: []PendingPermissionItem{{
			Source: SourceDesktop, CID: "11111111-2222-3333-4444-555555555555", SessionTitle: "装修主对话",
			Request: PermissionRequest{
				ID: "p1", Source: SourceDesktop, SessionID: "11111111-2222-3333-4444-555555555555",
				ToolName: "run_command", Command: "dir", AtMs: 1700000000000,
				Options: []PermissionOption{{OptionID: "allow_once", Name: "允许一次", Kind: "allow_once"}},
			},
		}},
		Questions: []PendingQuestionItem{{
			Source: SourceDesktop, CID: "22222222-3333-4444-5555-666666666666",
			Question: Question{
				ID: "q1", Source: SourceDesktop, SessionID: "22222222-3333-4444-5555-666666666666",
				Header: "选择", Question: "用哪个分支？", AtMs: 1700000000001,
				Options: []QuestionOption{{OptionID: "o1", Label: "main"}},
			},
		}},
		Running:     []RunningSessionItem{{Source: SourceDesktop, CID: "22222222-3333-4444-5555-666666666666", Title: "跑测试", StartedMs: 1700000000002}},
		ServerNowMs: 1700000000003,
	}
	b, err := json.Marshal(resp)
	if err != nil {
		t.Fatal(err)
	}
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(b, &raw); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"permissions", "questions", "running", "serverNowMs"} {
		if _, ok := raw[key]; !ok {
			t.Fatalf("wire key %q missing: %s", key, string(b))
		}
	}
	for _, want := range []string{
		`"source":"desktop"`, `"cid":"11111111-2222-3333-4444-555555555555"`,
		`"sessionTitle":"装修主对话"`, `"request":{`, `"toolName":"run_command"`,
		`"question":{`, `"startedMs":1700000000002`, `"serverNowMs":1700000000003`,
	} {
		if !strings.Contains(string(b), want) {
			t.Fatalf("missing %s in %s", want, string(b))
		}
	}

	// Round trip: the app decodes it back into the same value.
	var back ActivityResponse
	if err := json.Unmarshal(b, &back); err != nil {
		t.Fatal(err)
	}
	if len(back.Permissions) != 1 || back.Permissions[0].Request.Command != "dir" {
		t.Fatalf("permission round trip lost data: %+v", back.Permissions)
	}
	if len(back.Questions) != 1 || back.Questions[0].Question.Question != "用哪个分支？" {
		t.Fatalf("question round trip lost data: %+v", back.Questions)
	}
	if len(back.Running) != 1 || back.Running[0].StartedMs != 1700000000002 {
		t.Fatalf("running round trip lost data: %+v", back.Running)
	}
	// An omitted sessionTitle stays omitted rather than becoming "".
	if strings.Contains(string(b), `"sessionTitle":""`) {
		t.Fatalf("empty sessionTitle must stay off the wire: %s", string(b))
	}
}

// The phase-10 frame additions are pure additions: an old frame encodes exactly
// as before, and the new fields ride along only when set.
func TestPhase10FrameFieldsAreOmittedByDefault(t *testing.T) {
	b, err := json.Marshal(ServerFrame{Type: ServerTextDelta, Source: SourceDesktop, CID: "c1", Delta: "hi"})
	if err != nil {
		t.Fatal(err)
	}
	for _, banned := range []string{"queueId", "reason", "images"} {
		if strings.Contains(string(b), banned) {
			t.Fatalf("legacy frame grew a %q field: %s", banned, string(b))
		}
	}

	queued, err := json.Marshal(ServerFrame{
		Type: ServerDesktopBusyQueued, Source: SourceDesktop, CID: "c1",
		QueueID: "q_abc", Text: "你好", Images: []string{"att_1"}, Reason: "desktop_running_step",
		ClientMessageID: "cm1",
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		`"type":"desktop_busy_queued"`, `"queueId":"q_abc"`, `"text":"你好"`,
		`"images":["att_1"]`, `"reason":"desktop_running_step"`, `"clientMessageId":"cm1"`,
	} {
		if !strings.Contains(string(queued), want) {
			t.Fatalf("missing %s in %s", want, string(queued))
		}
	}
}

func TestPhase10FrameTypesAndCancelQueued(t *testing.T) {
	if ServerDesktopBusyQueued != "desktop_busy_queued" || ServerDesktopQueueCleared != "desktop_queue_cleared" {
		t.Fatalf("server frame types renamed: %s / %s", ServerDesktopBusyQueued, ServerDesktopQueueCleared)
	}
	if ClientCancelQueued != "cancel_queued" {
		t.Fatalf("client frame type renamed: %s", ClientCancelQueued)
	}

	// The upstream cancel_queued frame carries source, cid and the queue id.
	var f ClientFrame
	if err := json.Unmarshal([]byte(`{"type":"cancel_queued","source":"desktop","cid":"c1","queueId":"q_1"}`), &f); err != nil {
		t.Fatal(err)
	}
	if f.Type != ClientCancelQueued || f.Source != SourceDesktop || f.CID != "c1" || f.QueueID != "q_1" {
		t.Fatalf("cancel_queued did not decode: %+v", f)
	}

	// And a legacy prompt frame still decodes with an empty queue id.
	var legacy ClientFrame
	if err := json.Unmarshal([]byte(`{"type":"prompt","source":"cli","cid":"c2","text":"hi"}`), &legacy); err != nil {
		t.Fatal(err)
	}
	if legacy.QueueID != "" || legacy.Force {
		t.Fatalf("legacy prompt frame grew fields: %+v", legacy)
	}

	cleared, err := json.Marshal(ServerFrame{Type: ServerDesktopQueueCleared, Source: SourceDesktop, CID: "c1", QueueID: "q_1", Reason: "dispatched"})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(cleared), `"type":"desktop_queue_cleared"`) || !strings.Contains(string(cleared), `"reason":"dispatched"`) {
		t.Fatalf("cleared frame malformed: %s", string(cleared))
	}
}
