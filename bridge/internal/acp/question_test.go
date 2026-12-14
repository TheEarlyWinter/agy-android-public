package acp

// v1.4.1 fix 4.3 (ask_question cards), 6.2 (cold config) and 7.1 (desktop
// running sessions). The elicitation shapes mirror the Gate 0 capture from
// agy 1.5.29 verbatim.

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

func TestParseAskQuestionsShapes(t *testing.T) {
	cases := []struct {
		name string
		args string
		want int
	}{
		{"array of objects, string options", `{"questions":[{"question":"水果？","options":["苹果","香蕉"],"is_multi_select":false}]}`, 1},
		{"stringified questions", `{"questions":"[{\"question\":\"Q?\",\"options\":[\"a\"]}]"}`, 1},
		{"object options with aliases", `{"questions":[{"prompt":"Toppings?","isMultiSelect":true,"options":[{"label":"cheese","description":"咸"},{"title":"ham"}]}]}`, 1},
		{"bare array", `[{"text":"Pick?","options":["x","y"]}]`, 1},
		{"single unwrapped", `{"question":"One?","options":["a"]}`, 1},
		{"two questions", `{"questions":[{"question":"A?","options":["1"]},{"question":"B?","options":["2"],"multi_select":true}]}`, 2},
		{"no questions", `{"Command":"dir"}`, 0},
		{"empty", ``, 0},
	}
	for _, tc := range cases {
		items := parseAskQuestions(json.RawMessage(tc.args), nil)
		if len(items) != tc.want {
			t.Fatalf("%s: got %d items (%+v), want %d", tc.name, len(items), items, tc.want)
		}
	}
	// Spot-check the details the phone relies on.
	items := parseAskQuestions(json.RawMessage(`{"questions":[{"question":"水果？","options":["(Recommended) 苹果","香蕉"]}]}`), nil)
	if len(items) != 1 || items[0].ID != "0" || !items[0].AllowCustom || items[0].MultiSelect {
		t.Fatalf("item shape: %+v", items)
	}
	if len(items[0].Options) != 2 || items[0].Options[0].OptionID != "q0_opt0" || items[0].Options[1].OptionID != "q0_opt1" {
		t.Fatalf("option ids: %+v", items[0].Options)
	}
	if items[0].Options[0].Label != "(Recommended) 苹果" {
		t.Fatalf("recommended marker must survive: %q", items[0].Options[0].Label)
	}
	// rawInput fallback.
	items = parseAskQuestions(nil, json.RawMessage(`{"questions":[{"question":"R?","options":["a"]}]}`))
	if len(items) != 1 || items[0].Question != "R?" {
		t.Fatalf("rawInput fallback: %+v", items)
	}
	// The readable summary must not leak escaped JSON.
	sum := formatAskQuestionsSummary(items)
	if !strings.Contains(sum, "问题：R?") || strings.Contains(sum, `\"`) {
		t.Fatalf("summary: %q", sum)
	}
}

func elicitResult(t *testing.T, path string) (string, map[string]any) {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read elicitation reply: %v", err)
	}
	var res struct {
		Action  string         `json:"action"`
		Content map[string]any `json:"content"`
	}
	if err := json.Unmarshal(b, &res); err != nil {
		t.Fatalf("elicitation reply not JSON: %v (%s)", err, b)
	}
	return res.Action, res.Content
}

func TestElicitationCardEndToEnd(t *testing.T) {
	rec := newRecorder()
	out := filepath.Join(t.TempDir(), "elicit.json")
	// Even under "auto" approval a question must reach the phone.
	m := newApprovalManager(t, rec, t.TempDir(), "auto",
		"ACP_FAKE_MODE=elicitation", "ACP_FAKE_ELICIT_OUT="+out)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)

	f := rec.waitFor(t, protocol.ServerQuestion, 15*time.Second)
	q := f.Question
	if q == nil || len(q.Items) != 2 {
		t.Fatalf("question payload: %+v", q)
	}
	if q.Items[0].ID != "q1" || q.Items[0].MultiSelect || !q.Items[0].AllowCustom {
		t.Fatalf("q1 shape: %+v", q.Items[0])
	}
	if len(q.Items[0].Options) != 2 || q.Items[0].Options[1].OptionID != "q1_opt2" || q.Items[0].Options[1].Label != "banana" {
		t.Fatalf("q1 options: %+v", q.Items[0].Options)
	}
	if q.Items[1].ID != "q2" || !q.Items[1].MultiSelect || len(q.Items[1].Options) != 3 {
		t.Fatalf("q2 shape: %+v", q.Items[1])
	}
	// Top-level mirror of the first item (legacy clients).
	if q.Question != q.Items[0].Question || len(q.Options) != 2 {
		t.Fatalf("top-level mirror: %+v", q)
	}
	if perms, qs := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 0 || len(qs) != 1 {
		t.Fatalf("pending perms=%d questions=%d", len(perms), len(qs))
	}
	// Answer q1 by label, q2 by ids plus a custom Other text.
	err := m.ResolveQuestion(protocol.SourceDesktop, fakeCID, q.ID, nil, map[string][]string{
		"q1": {"banana"},
		"q2": {"q2_opt1", "q2_opt3", "extra spicy"},
	})
	if err != nil {
		t.Fatalf("ResolveQuestion: %v", err)
	}
	waitPromptDone(t, rec, done, true)

	action, content := elicitResult(t, out)
	if action != "accept" {
		t.Fatalf("action = %q, want accept (%v)", action, content)
	}
	if content["q1"] != "2" {
		t.Fatalf("q1 const = %v, want \"2\"", content["q1"])
	}
	got2, _ := content["q2"].([]any)
	if len(got2) != 2 || got2[0] != "1" || got2[1] != "3" {
		t.Fatalf("q2 consts = %v, want [1 3]", content["q2"])
	}
	if content["q2_other"] != "extra spicy" {
		t.Fatalf("q2_other = %v, want the custom text", content["q2_other"])
	}
	if _, ok := content["q1_other"]; ok {
		t.Fatalf("q1_other must stay absent when an option was picked: %v", content)
	}
}

func TestElicitationCustomOnlyAndMissingAnswer(t *testing.T) {
	rec := newRecorder()
	out := filepath.Join(t.TempDir(), "elicit.json")
	m := newApprovalManager(t, rec, t.TempDir(), "",
		"ACP_FAKE_MODE=elicitation", "ACP_FAKE_ELICIT_OUT="+out)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}
	done := startPrompt(t, m, ctx)
	f := rec.waitFor(t, protocol.ServerQuestion, 15*time.Second)
	q := f.Question

	// A multi-question answer must cover every question from a modern
	// client — and the card must survive the rejected attempt.
	if err := m.ResolveQuestion(protocol.SourceDesktop, fakeCID, q.ID, nil, map[string][]string{
		"q1": {"apple"},
	}); err == nil {
		t.Fatal("missing q2 answer was accepted")
	}
	if _, qs := m.Pending(protocol.SourceDesktop, fakeCID); len(qs) != 1 {
		t.Fatalf("card did not survive rejected answer: %d pending", len(qs))
	}
	// Custom-only answers land in the *_other fields.
	if err := m.ResolveQuestion(protocol.SourceDesktop, fakeCID, q.ID, nil, map[string][]string{
		"q1": {"durian"},
		"q2": {"no toppings please"},
	}); err != nil {
		t.Fatalf("custom answers rejected: %v", err)
	}
	waitPromptDone(t, rec, done, true)
	action, content := elicitResult(t, out)
	if action != "accept" || content["q1_other"] != "durian" || content["q2_other"] != "no toppings please" {
		t.Fatalf("content=%v action=%q", content, action)
	}
	if _, ok := content["q1"]; ok {
		t.Fatalf("q1 const must be absent for a custom answer: %v", content)
	}
}

func TestSplitModelThought(t *testing.T) {
	cat := protocol.SessionConfig{ThoughtLevels: []protocol.ConfigOption{{ID: "low"}, {ID: "medium"}, {ID: "high"}, {ID: "xhigh"}}}
	cases := []struct {
		id             string
		base, thought  string
	}{
		{"gemini-4-neon-high", "gemini-4-neon", "high"},
		{"gemini-4-hydrogen-low", "gemini-4-hydrogen", "low"},
		{"gemini-4-neon", "gemini-4-neon", ""},
		{"gemini-pro-orchestrator", "gemini-pro-orchestrator", ""},
		{"claude-opus-5-5-high", "", ""},
		{"", "", ""},
	}
	for _, tc := range cases {
		base, thought := splitModelThought(tc.id, cat)
		if base != tc.base || thought != tc.thought {
			t.Errorf("splitModelThought(%q) = (%q,%q), want (%q,%q)", tc.id, base, thought, tc.base, tc.thought)
		}
	}
	// No catalog yet: the built-in suffix set still splits.
	if base, thought := splitModelThought("gemini-4-carbon-xhigh", protocol.SessionConfig{}); base != "gemini-4-carbon" || thought != "xhigh" {
		t.Fatalf("builtin suffix split: (%q,%q)", base, thought)
	}
}

func TestCatalogPersistsAcrossRestart(t *testing.T) {
	state := t.TempDir()
	m := NewManager(Options{StateDir: state, Logger: discardLogger()})
	m.rememberCatalog(protocol.SessionConfig{
		Models:        []protocol.ModelOption{{ID: "gemini-4-neon", Name: "Neon"}},
		ThoughtLevels: []protocol.ConfigOption{{ID: "high"}},
		Modes:         []protocol.ConfigOption{{ID: "default"}},
	})
	m2 := NewManager(Options{StateDir: state, Logger: discardLogger()})
	cfg := m2.catalogConfig()
	if len(cfg.Models) != 1 || cfg.Models[0].ID != "gemini-4-neon" || len(cfg.ThoughtLevels) != 1 || len(cfg.Modes) != 1 {
		t.Fatalf("reloaded catalog: %+v", cfg)
	}
}

func discardLogger() *log.Logger { return log.New(io.Discard, "", 0) }

// writeBrainTranscript lays one transcript file into a fake brain tree.
func writeBrainTranscript(t *testing.T, genDir, cid, body string) {
	t.Helper()
	dir := filepath.Join(genDir, "antigravity", "brain", cid, ".system_generated", "logs")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "transcript.jsonl"), []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestRunningSessionsSeesDesktopWork(t *testing.T) {
	gen := t.TempDir()
	now := time.Now().UTC().Format(time.RFC3339)
	runningCID := "11111111-1111-4111-8111-111111111111"
	pendingCID := "22222222-2222-4222-8222-222222222222"
	idleCID := "33333333-3333-4333-8333-333333333333"
	writeBrainTranscript(t, gen, runningCID,
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"RUNNING","step_index":1,"created_at":"`+now+`","tool_calls":[{"name":"run_command"}]}`+"\n")
	writeBrainTranscript(t, gen, pendingCID,
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":1,"created_at":"`+now+`"}`+"\n"+
			`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":2,"created_at":"`+now+`","tool_calls":[{"name":"ask_question"}]}`+"\n")
	writeBrainTranscript(t, gen, idleCID,
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":1,"created_at":"`+now+`"}`+"\n")

	m := NewManager(Options{GenDir: gen, StateDir: t.TempDir(), Logger: discardLogger()})
	got := m.RunningSessions()
	byCID := map[string]protocol.RunningSessionItem{}
	for _, r := range got {
		byCID[r.CID] = r
	}
	if _, ok := byCID[runningCID]; !ok {
		t.Fatalf("RUNNING-step session missing from %+v", got)
	}
	if _, ok := byCID[pendingCID]; !ok {
		t.Fatalf("pending-tool session missing from %+v", got)
	}
	if _, ok := byCID[idleCID]; ok {
		t.Fatalf("just-finished session must not read as running (recent write excluded): %+v", got)
	}
	if byCID[runningCID].StartedMs == 0 {
		t.Fatalf("StartedMs should come from the RUNNING step: %+v", byCID[runningCID])
	}
}

func TestTranscriptHistoryBackfillsModel(t *testing.T) {
	gen := t.TempDir()
	cid := "44444444-4444-4444-8444-444444444444"
	now := time.Now().UTC().Format(time.RFC3339)
	body := `{"type":"USER_INPUT","source":"USER","status":"DONE","step_index":0,"created_at":"` + now + `","content":"你好"}` + "\n" +
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":1,"created_at":"` + now + `","model":"gemini-4-neon-high","content":"在的。"}` + "\n" +
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":2,"created_at":"` + now + `","model":"gemini-4-neon-xhigh","content":"还有事吗？"}` + "\n"
	writeBrainTranscript(t, gen, cid, body)

	m := NewManager(Options{
		Exe:      filepath.Join(t.TempDir(), "missing-agy"),
		GenDir:   gen,
		StateDir: t.TempDir(),
		Logger:   discardLogger(),
	})
	t.Cleanup(m.Close)
	resp, err := m.History(context.Background(), protocol.SourceDesktop, cid)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	if resp.Config == nil {
		t.Fatal("history carried no config")
	}
	if resp.Config.Model != "gemini-4-neon" || resp.Config.ThoughtLevel != "xhigh" {
		t.Fatalf("backfilled config = %q/%q, want gemini-4-neon/xhigh (newest planner model wins)", resp.Config.Model, resp.Config.ThoughtLevel)
	}
}

func TestTranscriptHistoryBackfillStillWarmsCatalogAndBroadcastsConfig(t *testing.T) {
	gen := t.TempDir()
	now := time.Now().UTC().Format(time.RFC3339)
	body := `{"type":"USER_INPUT","source":"USER","status":"DONE","step_index":0,"created_at":"` + now + `","content":"你好"}` + "\n" +
		`{"type":"PLANNER_RESPONSE","source":"MODEL","status":"DONE","step_index":1,"created_at":"` + now + `","model":"gemini-4-neon-xhigh","content":"在的。"}` + "\n"
	writeBrainTranscript(t, gen, fakeCID, body)

	rec := newRecorder()
	m := newApprovalManager(t, rec, gen, "ask")

	resp, err := m.History(context.Background(), protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	if resp.Config == nil || resp.Config.Model != "gemini-4-neon" || resp.Config.ThoughtLevel != "xhigh" {
		t.Fatalf("immediate backfill = %+v", resp.Config)
	}
	// Backfilling Model/ThoughtLevel on a fresh cold bridge (no catalog.json
	// yet) must NOT skip warmConfigAsync: the warm-up has to broadcast the
	// full option lists via session_config and persist catalog.json.
	f := rec.waitFor(t, protocol.ServerSessionConfig, 15*time.Second)
	if f.Config == nil || len(f.Config.Models) == 0 {
		t.Fatalf("session_config missing warmed models: %+v", f.Config)
	}
	if _, err := os.Stat(filepath.Join(m.opts.StateDir, "catalog.json")); err != nil {
		t.Fatalf("catalog.json was not persisted after backfill warm-up: %v", err)
	}
}

func TestTranscriptAskQuestionReadableOutput(t *testing.T) {
	args := parseTranscriptArgs([]byte(`{"questions":[{"question":"Which fruit?","options":["apple","banana"],"is_multi_select":false}]}`))
	if args.Questions == "" || !strings.Contains(args.Questions, "Which fruit?") || !strings.Contains(args.Questions, "apple") {
		t.Fatalf("Questions summary = %q", args.Questions)
	}
	if strings.Contains(args.Questions, `\"`) {
		t.Fatalf("summary leaked escaped JSON: %q", args.Questions)
	}
}
