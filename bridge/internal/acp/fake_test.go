package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// The fake agent is this very test binary re-executed with ACP_FAKE_HELPER=1.
// It speaks real JSON-RPC over stdin/stdout, so the manager's process handling,
// framing, ordering and permission round trip are exercised for real.

const fakeCID = "9f000000-1111-2222-3333-444444444444"

func TestMain(m *testing.M) {
	if os.Getenv("ACP_FAKE_HELPER") == "1" {
		fakeMain()
		return
	}
	os.Exit(m.Run())
}

func writeLine(v any) {
	b, _ := json.Marshal(v)
	b = append(b, '\n')
	_, _ = os.Stdout.Write(b)
}

func writeResult(id json.RawMessage, result any) {
	writeLine(map[string]any{"jsonrpc": "2.0", "id": id, "result": result})
}

func writeError(id json.RawMessage, code int, msg string) {
	writeLine(map[string]any{"jsonrpc": "2.0", "id": id, "error": map[string]any{"code": code, "message": msg}})
}

func notify(method string, params any) {
	writeLine(map[string]any{"jsonrpc": "2.0", "method": method, "params": params})
}

func update(sessionID string, body map[string]any) {
	notify("session/update", map[string]any{"sessionId": sessionID, "update": body})
}

func fakeMain() {
	mode := os.Getenv("ACP_FAKE_MODE")
	marker := os.Getenv("ACP_FAKE_MARKER")
	permOut := os.Getenv("ACP_FAKE_PERM_OUT")
	elicitOut := os.Getenv("ACP_FAKE_ELICIT_OUT")
	cancelOut := os.Getenv("ACP_FAKE_CANCEL_OUT")
	closeOut := os.Getenv("ACP_FAKE_CLOSE_OUT")
	loadOut := os.Getenv("ACP_FAKE_LOAD_OUT")
	// A test can ask the fake to write the turn it just produced into a real
	// transcript file, so the live builder's numbering and the reader's can be
	// compared on the same turn (audit S4).
	transcriptOut := os.Getenv("ACP_FAKE_TRANSCRIPT")

	models := map[string]any{
		"availableModels": []any{
			map[string]any{"modelId": "gemini-4-neon-high", "name": "Gemini 4 Neon (High)"},
			map[string]any{"modelId": "gemini-4-carbon-medium", "name": "Gemini 4 Carbon (Medium)"},
			map[string]any{"modelId": "gemini-pro-orchestrator-neon", "name": "Orchestrator (Neon)"},
			map[string]any{"modelId": "claude-opus-5-5-high", "name": "Claude Opus 5.5 (High)"},
			map[string]any{"modelId": "claude-sonnet-5-5-low", "name": "Claude Sonnet 5.5 (Low)"},
		},
		"currentModelId": "gemini-4-neon-high",
	}
	modes := map[string]any{
		"currentModeId": "default",
		"availableModes": []any{
			map[string]any{"id": "default", "name": "Default"},
			map[string]any{"id": "accept-edits", "name": "Accept edits"},
			map[string]any{"id": "plan", "name": "Plan"},
		},
	}
	configOptions := func(model string) []any {
		return []any{
			map[string]any{
				"id": "model", "name": "Model", "category": "model", "type": "select",
				"currentValue": model,
				"options": []any{
					map[string]any{"value": "gemini-4-neon", "name": "Gemini 4 Neon"},
					map[string]any{"value": "gemini-4-carbon", "name": "Gemini 4 Carbon"},
					map[string]any{"value": "gemini-pro-orchestrator-neon", "name": "Orchestrator (Neon)"},
					map[string]any{"value": "claude-opus-5-5", "name": "Claude Opus 5.5"},
				},
			},
			map[string]any{
				"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "type": "select",
				"currentValue": "high",
				"options": []any{
					map[string]any{"value": "low", "name": "Low"},
					map[string]any{"value": "medium", "name": "Medium"},
					map[string]any{"value": "high", "name": "High"},
					map[string]any{"value": "xhigh", "name": "Extra"},
				},
			},
			map[string]any{
				"id": "mode", "name": "Mode", "category": "mode", "type": "select",
				"currentValue": "default",
				"options": []any{
					map[string]any{"value": "default", "name": "Default"},
					map[string]any{"value": "accept-edits", "name": "Accept edits"},
					map[string]any{"value": "plan", "name": "Plan"},
				},
			},
		}
	}
	sessionResult := func() map[string]any {
		return map[string]any{
			"sessionId":     fakeCID,
			"models":        models,
			"modes":         modes,
			"configOptions": configOptions("gemini-4-neon"),
		}
	}

	type promptState struct {
		id      json.RawMessage
		sess    string
		waiting bool
		permID  json.RawMessage
	}
	var prompt promptState
	var lastPrompt string

	// appendTranscriptTurn writes the turn the fake just emitted, in the real
	// host's shape: one step per row, the tool result two steps after the
	// planner record that issued it (the reader matches results by exactly
	// that arithmetic).
	appendTranscriptTurn := func() {
		if transcriptOut == "" {
			return
		}
		prev, _ := os.ReadFile(transcriptOut)
		base := strings.Count(string(prev), "\n")
		step := base + 1
		const at = "2026-12-09T10:00:05Z"
		rows := []any{
			map[string]any{"step_index": base, "source": "USER_EXPLICIT", "type": "USER_INPUT", "status": "DONE",
				"created_at": at, "content": "<USER_REQUEST>\n" + lastPrompt + "\n</USER_REQUEST>"},
			map[string]any{"step_index": step, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
				"created_at": at, "thinking": "思考中…", "content": "你好，我来跑个命令。"},
			map[string]any{"step_index": step + 1, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
				"created_at": at, "tool_calls": []any{map[string]any{"name": "run_command",
					"args": map[string]any{"CommandLine": "dir"}}}},
			map[string]any{"step_index": step + 2, "source": "MODEL", "type": "GENERIC", "status": "DONE",
				"created_at": at, "content": "Created At: a\nCompleted At: b\ndone"},
			map[string]any{"step_index": step + 3, "source": "MODEL", "type": "PLANNER_RESPONSE", "status": "DONE",
				"created_at": at, "content": "完成。"},
		}
		f, err := os.OpenFile(transcriptOut, os.O_APPEND|os.O_WRONLY, 0o644)
		if err != nil {
			return
		}
		defer f.Close()
		for _, row := range rows {
			line, _ := json.Marshal(row)
			_, _ = f.Write(append(line, '\n'))
		}
	}

	// transcripts is what the fake agent has on disk: session/load replays it
	// and a prompt appends to it, exactly like the real agent. A session seen
	// for the first time gets the canned transcript the tests assert on.
	transcripts := map[string][]map[string]any{}
	seed := func(sess string) {
		transcripts[sess] = []map[string]any{
			{"sessionUpdate": "session_info_update", "title": "历史会话"},
			{"sessionUpdate": "user_message_chunk", "content": map[string]any{"type": "text", "text": "第一问"}},
			{"sessionUpdate": "agent_thought_chunk", "content": map[string]any{"type": "text", "text": "先想想"}},
			{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "第一答"}},
			{
				"sessionUpdate": "tool_call", "toolCallId": "call_hist", "title": "Edit file",
				"kind": "edit", "status": "completed", "name": "edit_file",
				"args": map[string]any{"Path": `"C:\\tmp\\a.txt"`},
				"content": []any{map[string]any{
					"type": "diff", "path": "C:\\tmp\\a.txt", "oldText": "old", "newText": "new",
				}},
			},
		}
	}
	// emit records an update in the transcript and pushes it to the client, so
	// a later session/load replays what the turn produced.
	emit := func(sess string, body map[string]any) {
		transcripts[sess] = append(transcripts[sess], body)
		update(sess, body)
	}
	turns := 0

	reader := bufio.NewReader(os.Stdin)
	crashedOnce := false
	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			return
		}
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		var msg struct {
			JSONRPC string          `json:"jsonrpc"`
			ID      json.RawMessage `json:"id"`
			Method  string          `json:"method"`
			Params  json.RawMessage `json:"params"`
			Result  json.RawMessage `json:"result"`
		}
		if err := json.Unmarshal([]byte(line), &msg); err != nil {
			continue
		}

		// A response to our own permission request.
		if msg.Method == "" && len(msg.ID) > 0 && prompt.waiting {
			// Compare the id verbatim: agy numbers permission requests with a
			// string ("jetski-acp-front:2"), and the fake rejects any answer
			// that does not echo its own id back, exactly like the front does.
			if string(bytesTrimSpace(msg.ID)) == string(bytesTrimSpace(prompt.permID)) {
				if mode == "elicitation" {
					// Record the verbatim form result the bridge sent
					// back, then finish the turn like a permission answer.
					if elicitOut != "" {
						_ = os.WriteFile(elicitOut, msg.Result, 0o644)
					}
					prompt.waiting = false
					emit(prompt.sess, map[string]any{
						"sessionUpdate": "tool_call_update", "toolCallId": "call_1",
						"title": "Run ask_question", "kind": "other", "status": "completed", "name": "ask_question",
					})
					emit(prompt.sess, map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "收到回答。"}})
					appendTranscriptTurn()
					writeResult(prompt.id, map[string]any{"stopReason": "end_turn"})
					continue
				}
				var res struct {
					Outcome struct {
						Outcome  string `json:"outcome"`
						OptionID string `json:"optionId"`
					} `json:"outcome"`
				}
				_ = json.Unmarshal(msg.Result, &res)
				if permOut != "" {
					_ = os.WriteFile(permOut, []byte(res.Outcome.Outcome+":"+res.Outcome.OptionID), 0o644)
				}
				prompt.waiting = false
				emit(prompt.sess, map[string]any{
					"sessionUpdate": "tool_call", "toolCallId": fmt.Sprintf("call_%d", turns),
					"title": "Run command", "kind": "execute", "status": "completed",
					"content": []any{map[string]any{"type": "content", "content": map[string]any{"type": "text", "text": "done"}}},
				})
				emit(prompt.sess, map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "完成。"}})
				appendTranscriptTurn()
				writeResult(prompt.id, map[string]any{"stopReason": "end_turn"})
				continue
			}
		}

		switch msg.Method {
		case "initialize":
			writeResult(msg.ID, map[string]any{
				"protocolVersion": 1,
				"agentCapabilities": map[string]any{
					"loadSession":        true,
					"promptCapabilities": map[string]any{"image": true},
				},
				"agentInfo": map[string]any{"name": "fake agy", "version": "test"},
			})
			if mode == "crash" && !crashedOnce {
				crashedOnce = true
				if marker != "" {
					if _, err := os.Stat(marker); err != nil {
						_ = os.WriteFile(marker, []byte("1"), 0o644)
						os.Exit(3) // simulate a crash right after the handshake
					}
				}
			}
		case "initialized":
			// notification, no response
		case "session/new":
			if mode == "auth" {
				writeError(msg.ID, -32000, "Authentication required")
				continue
			}
			writeResult(msg.ID, sessionResult())
		case "session/close":
			// Phase 8: the bridge closes a cached worker so the next load
			// replays from disk. The marker file records the call; with
			// ACP_FAKE_CLOSE_OUT set, the close also lands one "desktop
			// side" reply in the transcript, simulating the write the
			// cached worker could not see.
			var cp struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(msg.Params, &cp)
			sess := cp.SessionID
			if sess == "" {
				sess = fakeCID
			}
			// v1.3.1: one close can be made to fail, so the bridge's
			// never-poison-the-signature rule gets a real failure to react to.
			// The marker makes it fail exactly once: the retry then succeeds,
			// which is what proves the next poll can still catch up.
			if failOnce := os.Getenv("ACP_FAKE_CLOSE_FAIL_ONCE"); failOnce != "" {
				if _, ferr := os.Stat(failOnce); ferr != nil {
					_ = os.WriteFile(failOnce, []byte("failed once\n"), 0o644)
					writeError(msg.ID, -32000, "close refused")
					continue
				}
			}
			if closeOut != "" {
				f, ferr := os.OpenFile(closeOut, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
				if ferr == nil {
					_, _ = f.WriteString("close " + sess + "\n")
					_ = f.Close()
				}
				if _, ok := transcripts[sess]; !ok {
					seed(sess)
				}
				transcripts[sess] = append(transcripts[sess], map[string]any{
					"sessionUpdate": "agent_message_chunk",
					"content":       map[string]any{"type": "text", "text": "电脑端新回复"},
				})
			}
			writeResult(msg.ID, map[string]any{})
		case "session/load":
			if loadOut != "" {
				f, ferr := os.OpenFile(loadOut, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
				if ferr == nil {
					_, _ = f.WriteString("load\n")
					_ = f.Close()
				}
			}
			if mode == "slowload" {
				time.Sleep(400 * time.Millisecond) // a big transcript still replaying
			}
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(msg.Params, &p)
			sess := p.SessionID
			if sess == "" {
				sess = fakeCID
			}
			if _, ok := transcripts[sess]; !ok {
				seed(sess)
			}
			for _, body := range transcripts[sess] {
				update(sess, body)
			}
			res := sessionResult()
			res["sessionId"] = sess
			writeResult(msg.ID, res)
		case "session/list":
			writeResult(msg.ID, map[string]any{"sessions": []any{
				map[string]any{"sessionId": fakeCID, "cwd": "C:\\tmp", "title": "会话一", "updatedAt": "2026-12-08T10:00:00Z"},
				map[string]any{"sessionId": "aaaaaaaa-1111-2222-3333-444444444444", "cwd": "C:\\tmp", "title": "", "updatedAt": "2026-12-08T09:00:00Z"},
			}})
		case "session/prompt":
			var p struct {
				SessionID string `json:"sessionId"`
				Prompt    []struct {
					Type string `json:"type"`
					Text string `json:"text"`
				} `json:"prompt"`
			}
			_ = json.Unmarshal(msg.Params, &p)
			sess := p.SessionID
			turns++
			// The real agent does not echo the prompt; it lands in the on-disk
			// transcript all the same, which is what session/load replays.
			var promptText strings.Builder
			for _, block := range p.Prompt {
				if block.Type == "text" {
					promptText.WriteString(block.Text)
				}
			}
			lastPrompt = promptText.String()
			if promptText.Len() > 0 {
				transcripts[sess] = append(transcripts[sess], map[string]any{
					"sessionUpdate": "user_message_chunk",
					"content":       map[string]any{"type": "text", "text": promptText.String()},
				})
			}
			emit(sess, map[string]any{"sessionUpdate": "agent_thought_chunk", "content": map[string]any{"type": "text", "text": "思考中…"}})
			emit(sess, map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "你好，"}})
			if mode == "holdprompt" {
				// Hold the turn open with no permission request: only a
				// session/cancel (or stdin closing) ends it. This is the
				// shape the cancel/steer lock tests need.
				prompt = promptState{id: msg.ID, sess: sess, waiting: true}
				break
			}
			emit(sess, map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "我来跑个命令。"}})
			// Defaults describe an ordinary run_command; the approval-policy
			// tests switch the shape to a destructive command or an
			// ask_question choice request.
			toolName, toolKind, toolTitle, command := "run_command", "execute", "Run command", "dir"
			switch mode {
			case "danger":
				command = `rm -rf /`
			case "question", "elicitation":
				toolName, toolKind, toolTitle, command = "ask_question", "ask_question", "Ask question", ""
			case "secret":
				command = `export API_KEY=abc123 && echo Bearer sk-live-zzz`
			}
			emit(sess, map[string]any{
				"sessionUpdate": "tool_call", "toolCallId": fmt.Sprintf("call_%d", turns), "title": toolTitle,
				"kind": toolKind, "status": "pending", "name": toolName,
				"args": map[string]any{"Command": `"` + command + `"`},
			})
			if mode == "elicitation" {
				// The Gate 0 native shape (agy 1.5.29): a form
				// elicitation with a string id, one single-select and
				// one multi-select question, each with an Other field.
				elicitID := json.RawMessage(`"jetski-acp-front:2"`)
				prompt = promptState{id: msg.ID, sess: sess, waiting: true, permID: elicitID}
				writeLine(map[string]any{
					"jsonrpc": "2.0", "id": elicitID, "method": "elicitation/create",
					"params": map[string]any{
						"sessionId": sess, "toolCallId": "call_1", "mode": "form",
						"message": "The agent has 2 questions.",
						"requestedSchema": map[string]any{
							"type": "object",
							"properties": map[string]any{
								"q1": map[string]any{
									"type": "string", "title": "Which fruit?",
									"oneOf": []any{
										map[string]any{"const": "1", "title": "apple"},
										map[string]any{"const": "2", "title": "banana"},
									},
								},
								"q1_other": map[string]any{
									"type": "string", "title": "Other",
									"description": "Optional free-form answer to: Which fruit?",
								},
								"q2": map[string]any{
									"type": "array", "title": "Which toppings?",
									"items": map[string]any{
										"anyOf": []any{
											map[string]any{"const": "1", "title": "cheese"},
											map[string]any{"const": "2", "title": "pepperoni"},
											map[string]any{"const": "3", "title": "mushroom"},
										},
									},
								},
								"q2_other": map[string]any{
									"type": "string", "title": "Other",
									"description": "Optional free-form answer to: Which toppings?",
								},
							},
						},
					},
				})
				break
			}
			// Ask the client for permission, exactly like the real agent. The
			// real one id this request with a string, so "strid" mode does too.
			permID := json.RawMessage("900")
			if mode == "strid" {
				permID = json.RawMessage(`"jetski-acp-front:2"`)
			}
			prompt = promptState{id: msg.ID, sess: sess, waiting: true, permID: permID}
			writeLine(map[string]any{
				"jsonrpc": "2.0", "id": permID, "method": "session/request_permission",
				"params": map[string]any{
					"sessionId": sess,
					"toolCall": map[string]any{
						"toolCallId": "call_1", "title": toolTitle, "kind": toolKind,
						"status": "pending", "name": toolName,
						"rawInput": map[string]any{"Command": command},
					},
					"options": []any{
						map[string]any{"optionId": "allow_once", "name": "允许一次", "kind": "allow_once"},
						map[string]any{"optionId": "allow_always", "name": "总是允许", "kind": "allow_always"},
						map[string]any{"optionId": "reject_once", "name": "拒绝", "kind": "reject_once"},
					},
				},
			})
		case "session/set_config_option":
			var p struct {
				ConfigID string `json:"configId"`
				Value    string `json:"value"`
			}
			_ = json.Unmarshal(msg.Params, &p)
			opts := configOptions("gemini-4-neon")
			for _, raw := range opts {
				opt := raw.(map[string]any)
				if opt["id"] == p.ConfigID {
					opt["currentValue"] = p.Value
				}
			}
			writeResult(msg.ID, map[string]any{"configOptions": opts})
		case "session/cancel":
			if cancelOut != "" {
				_ = os.WriteFile(cancelOut, []byte("cancel\n"), 0o644)
			}
			if prompt.waiting && len(prompt.id) > 0 {
				writeResult(prompt.id, map[string]any{"stopReason": "cancelled"})
				prompt.waiting = false
			}
		default:
			if msg.Method != "" && len(msg.ID) > 0 {
				writeError(msg.ID, -32601, "fake: unknown method "+msg.Method)
			}
		}
	}
}

// ---------------------------------------------------------------------------
// test helpers
// ---------------------------------------------------------------------------

type recorder struct {
	mu     sync.Mutex
	frames []protocol.ServerFrame
	ch     chan protocol.ServerFrame
}

func newRecorder() *recorder { return &recorder{ch: make(chan protocol.ServerFrame, 256)} }

func (r *recorder) emit(f protocol.ServerFrame) {
	r.mu.Lock()
	r.frames = append(r.frames, f)
	r.mu.Unlock()
	select {
	case r.ch <- f:
	default:
	}
}

func (r *recorder) snapshot() []protocol.ServerFrame {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]protocol.ServerFrame, len(r.frames))
	copy(out, r.frames)
	return out
}

func (r *recorder) waitFor(t *testing.T, typ string, timeout time.Duration) protocol.ServerFrame {
	t.Helper()
	deadline := time.After(timeout)
	for {
		select {
		case <-deadline:
			t.Fatalf("timed out waiting for frame %q; got %v", typ, frameTypes(r.snapshot()))
		case f := <-r.ch:
			if f.Type == typ {
				return f
			}
		}
	}
}

func frameTypes(frames []protocol.ServerFrame) []string {
	out := make([]string, 0, len(frames))
	for _, f := range frames {
		out = append(out, f.Type)
	}
	return out
}

func newTestManager(t *testing.T, rec *recorder) (*Manager, string) {
	t.Helper()
	state := t.TempDir()
	m := NewManager(Options{
		Exe:         os.Args[0],
		GenDir:      t.TempDir(),
		StateDir:    state,
		IdleTimeout: time.Minute,
		Env:         []string{"ACP_FAKE_HELPER=1"},
	})
	m.SetSink(rec.emit)
	t.Cleanup(m.Close)
	return m, state
}

// ---------------------------------------------------------------------------
// tests
// ---------------------------------------------------------------------------

func TestNewSessionKeepsOnlyGeminiModels(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	resp, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), "")
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	if resp.CID != fakeCID {
		t.Fatalf("cid = %s", resp.CID)
	}
	if resp.Config.ThoughtLevel != "high" || resp.Config.Mode != "default" {
		t.Fatalf("config axes lost: %+v", resp.Config)
	}
	if len(resp.Config.Models) == 0 {
		t.Fatal("no models returned")
	}
	for _, m := range resp.Config.Models {
		if !strings.HasPrefix(m.ID, "gemini-") {
			t.Fatalf("non-Gemini model leaked: %s", m.ID)
		}
	}
	found := false
	for _, m := range resp.Config.Models {
		if m.ID == "gemini-pro-orchestrator-neon" {
			found = true
		}
	}
	if !found {
		t.Fatal("orchestrator model missing")
	}
	if len(resp.Config.ThoughtLevels) != 4 || len(resp.Config.Modes) != 3 {
		t.Fatalf("levels=%d modes=%d", len(resp.Config.ThoughtLevels), len(resp.Config.Modes))
	}
}

func TestPromptStreamsFramesAndPermission(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)

	// Record what the agent received as the permission answer.
	permOut := filepath.Join(t.TempDir(), "perm.txt")
	m.opts.Env = append(m.opts.Env, "ACP_FAKE_PERM_OUT="+permOut)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatalf("New: %v", err)
	}

	done := make(chan struct {
		stop string
		err  error
	}, 1)
	go func() {
		stop, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "你好", []Image{
			{MIME: "image/png", Data: []byte{0x89, 'P', 'N', 'G'}},
		})
		done <- struct {
			stop string
			err  error
		}{stop, err}
	}()

	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if perm.Permission == nil || perm.Permission.ToolName != "run_command" {
		t.Fatalf("permission payload: %+v", perm.Permission)
	}
	if perm.Permission.Command != "dir" {
		t.Fatalf("command not normalized: %q", perm.Permission.Command)
	}
	if len(perm.Permission.Options) != 3 {
		t.Fatalf("options = %+v", perm.Permission.Options)
	}
	// It must be visible as pending for a reconnecting phone.
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 1 {
		t.Fatalf("pending perms = %d", len(perms))
	}

	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}

	select {
	case res := <-done:
		if res.err != nil {
			t.Fatalf("Prompt: %v", res.err)
		}
		if res.stop != "end_turn" {
			t.Fatalf("stop = %q", res.stop)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("prompt did not finish")
	}

	b, err := os.ReadFile(permOut)
	if err != nil {
		t.Fatalf("agent never received the answer: %v", err)
	}
	if string(b) != "selected:allow_once" {
		t.Fatalf("agent got %q", b)
	}

	var sawText, sawThought, sawTool, sawDone bool
	for _, f := range rec.snapshot() {
		switch f.Type {
		case protocol.ServerTextDelta:
			sawText = true
		case protocol.ServerThoughtDelta:
			sawThought = true
		case protocol.ServerToolCall:
			sawTool = true
			if f.Message != nil && f.Message.Tool != nil && f.Message.Tool.Command != "dir" {
				t.Errorf("tool command = %q", f.Message.Tool.Command)
			}
		case protocol.ServerTurnDone:
			sawDone = true
			if f.StopReason != "end_turn" {
				t.Errorf("turn_done stop = %q", f.StopReason)
			}
		}
	}
	if !sawText || !sawThought || !sawTool || !sawDone {
		t.Fatalf("missing frames: text=%v thought=%v tool=%v done=%v (%v)",
			sawText, sawThought, sawTool, sawDone, frameTypes(rec.snapshot()))
	}
	// The pending cache must be empty again.
	if perms, _ := m.Pending(protocol.SourceDesktop, fakeCID); len(perms) != 0 {
		t.Fatalf("permission still pending after answer")
	}
}

func TestHistoryReplaysAndNormalizes(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	hist, err := m.History(ctx, protocol.SourceDesktop, fakeCID)
	if err != nil {
		t.Fatalf("History: %v", err)
	}
	if len(hist.Messages) < 4 {
		t.Fatalf("history too short: %+v", hist.Messages)
	}
	var sawUser, sawAssistant, sawThought, sawTool, sawDiff bool
	for _, msg := range hist.Messages {
		switch msg.Role {
		case protocol.RoleUser:
			sawUser = sawUser || strings.Contains(msg.Text, "第一问")
		case protocol.RoleAssistant:
			if strings.Contains(msg.Text, "第一答") {
				sawAssistant = true
			}
		case protocol.RoleThought:
			sawThought = sawThought || strings.Contains(msg.Thought, "先想想")
		case protocol.RoleTool:
			if msg.Tool != nil && msg.Tool.ID == "call_hist" {
				sawTool = true
				if msg.Tool.Path != `C:\tmp\a.txt` {
					t.Errorf("tool path = %q", msg.Tool.Path)
				}
			}
		}
		if msg.Diff != nil && msg.Diff.Path == `C:\tmp\a.txt` && msg.Diff.NewText == "new" {
			sawDiff = true
		}
	}
	if !sawUser || !sawAssistant || !sawThought || !sawTool || !sawDiff {
		t.Fatalf("history lost content: user=%v assistant=%v thought=%v tool=%v diff=%v (%+v)",
			sawUser, sawAssistant, sawThought, sawTool, sawDiff, hist.Messages)
	}
	if hist.Config == nil || hist.Config.ThoughtLevel != "high" {
		t.Fatalf("history config missing: %+v", hist.Config)
	}
	// History replay must not emit streaming frames.
	for _, f := range rec.snapshot() {
		if f.Type == protocol.ServerTextDelta {
			t.Fatal("history replay leaked a text_delta")
		}
	}
}

func TestAuthRequiredIsMappedToChineseHint(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	m.opts.Env = append(m.opts.Env, "ACP_FAKE_MODE=auth")
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	_, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), "")
	if err == nil {
		t.Fatal("expected an auth error")
	}
	if !errors.Is(err, ErrAuthRequired) {
		t.Fatalf("error is not ErrAuthRequired: %v", err)
	}
	if !strings.Contains(err.Error(), "请先在电脑终端登录一次 agy") {
		t.Fatalf("hint missing: %v", err)
	}
	// The one remaining source must be reported unavailable with the same hint.
	infos := m.Availability(ctx)
	if len(infos) != 1 {
		t.Fatalf("availability: %+v", infos)
	}
	if infos[0].Source != protocol.SourceDesktop {
		t.Fatalf("availability source: %+v", infos[0])
	}
	if infos[0].Available || !strings.Contains(infos[0].Unavailable, "登录") {
		t.Fatalf("desktop availability: %+v", infos[0])
	}
}

func TestCrashRestartAndReattach(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	marker := filepath.Join(t.TempDir(), "crashed")
	m.opts.Env = append(m.opts.Env, "ACP_FAKE_MODE=crash", "ACP_FAKE_MARKER="+marker)

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// First handshake succeeds, then the process dies mid-session.
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err == nil {
		t.Skip("fake did not crash as configured")
	}
	if _, err := os.Stat(marker); err != nil {
		t.Fatalf("fake never crashed: %v", err)
	}
	// The next call starts a fresh process; the session is re-attached with
	// session/load before the prompt is sent.
	list, err := m.List(ctx, protocol.SourceDesktop)
	if err != nil {
		t.Fatalf("List after crash: %v", err)
	}
	if len(list) == 0 {
		t.Fatal("no sessions after restart")
	}
	if _, err := m.History(ctx, protocol.SourceDesktop, fakeCID); err != nil {
		t.Fatalf("History after restart: %v", err)
	}
}

func TestIdleReclaimRestartsOnDemand(t *testing.T) {
	rec := newRecorder()
	state := t.TempDir()
	m := NewManager(Options{
		Exe: os.Args[0], GenDir: t.TempDir(), StateDir: state,
		IdleTimeout: 20 * time.Millisecond,
		Env:         []string{"ACP_FAKE_HELPER=1"},
	})
	m.SetSink(rec.emit)
	defer m.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	ss := m.sourceState(protocol.SourceDesktop)
	ss.bootMu.Lock()
	first := ss.client
	ss.bootMu.Unlock()
	if first == nil {
		t.Fatal("no process after New")
	}

	time.Sleep(80 * time.Millisecond)
	m.reclaim()

	ss.bootMu.Lock()
	afterReclaim := ss.client
	ss.bootMu.Unlock()
	if afterReclaim != nil {
		t.Fatal("idle process was not reclaimed")
	}
	select {
	case <-first.dead:
	default:
		t.Fatal("reclaimed process is still running")
	}

	// The next request must transparently start a new process.
	list, err := m.List(ctx, protocol.SourceDesktop)
	if err != nil {
		t.Fatalf("List after reclaim: %v", err)
	}
	if len(list) == 0 {
		t.Fatal("no sessions after reclaim")
	}
	ss.bootMu.Lock()
	second := ss.client
	ss.bootMu.Unlock()
	if second == nil || second == first {
		t.Fatal("a fresh process should have been started")
	}
}

func TestConfigRejectsNonGeminiAndMergesAxes(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	bad := "claude-opus-5-5"
	if _, err := m.Config(ctx, protocol.SourceDesktop, fakeCID, protocol.SessionConfigRequest{Model: &bad}); err == nil {
		t.Fatal("non-Gemini model must be rejected")
	}
	mode := "plan"
	cfg, err := m.Config(ctx, protocol.SourceDesktop, fakeCID, protocol.SessionConfigRequest{Mode: &mode})
	if err != nil {
		t.Fatalf("Config: %v", err)
	}
	if cfg.Mode != "plan" {
		t.Fatalf("mode = %q", cfg.Mode)
	}
	if len(cfg.Models) == 0 {
		t.Fatal("model catalog lost after a mode change")
	}
}

func TestPendingPersistsAcrossManagers(t *testing.T) {
	rec := newRecorder()
	m, state := newTestManager(t, rec)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	go func() { _, _ = m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "hi", nil) }()
	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)

	// A second manager over the same state dir restores the card as an
	// orphan. It is not re-pushed as an actionable todo: no live ACP
	// request stands behind it any more.
	m2 := NewManager(Options{Exe: os.Args[0], GenDir: t.TempDir(), StateDir: state,
		Env: []string{"ACP_FAKE_HELPER=1"}})
	defer m2.Close()
	perms, _ := m2.Pending(protocol.SourceDesktop, fakeCID)
	if len(perms) != 0 {
		t.Fatalf("orphan card re-pushed as pending after restart: %+v", perms)
	}
	if err := m2.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); !errors.Is(err, ErrPendingExpired) {
		t.Fatalf("orphan answer: got %v, want ErrPendingExpired", err)
	}
	// The live manager still owns the real request.
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("live resolve: %v", err)
	}
}

// ---------------------------------------------------------------------------
// pure unit tests
// ---------------------------------------------------------------------------

func TestToConfigDropsThirdPartyModels(t *testing.T) {
	var res sessionResult
	raw := `{"sessionId":"x","models":{"availableModels":[
		{"modelId":"gemini-4-neon-high","name":"Neon"},
		{"modelId":"gemini-pro-orchestrator","name":"Orch"},
		{"modelId":"claude-opus-5-5","name":"Opus"}],"currentModelId":"claude-opus-5-5"},
		"configOptions":[{"id":"model","category":"model","currentValue":"gemini-4-neon",
		"options":[{"value":"gemini-4-neon","name":"Neon"},{"value":"claude-sonnet-5-5","name":"Sonnet"}]}]}`
	if err := json.Unmarshal([]byte(raw), &res); err != nil {
		t.Fatal(err)
	}
	cfg := toConfig(res)
	if len(cfg.Models) != 1 || cfg.Models[0].ID != "gemini-4-neon" {
		t.Fatalf("models = %+v", cfg.Models)
	}
	if cfg.Model != "gemini-4-neon" {
		t.Fatalf("model = %q (a claude current model must not survive)", cfg.Model)
	}
}

func TestArgStringUnquotesTwice(t *testing.T) {
	cases := map[string]string{
		`{"Path":"\"C:\\\\tmp\\\\a.txt\""}`: `C:\tmp\a.txt`,
		`{"Command":"dir"}`:                 "dir",
		`{"command":"ls -la"}`:              "ls -la",
	}
	for raw, want := range cases {
		got := argString(json.RawMessage(raw), "Path", "Command", "command")
		if got != want {
			t.Errorf("%s: got %q want %q", raw, got, want)
		}
	}
	if argString(nil, "Path") != "" {
		t.Error("nil args must be empty")
	}
}

func TestDecodeUpdateHandlesBothContentShapes(t *testing.T) {
	chunk := `{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hi"}}`
	u, ok := decodeUpdate(json.RawMessage(chunk))
	if !ok || u.Text != "hi" {
		t.Fatalf("chunk decode: %+v ok=%v", u, ok)
	}
	tool := `{"sessionUpdate":"tool_call","toolCallId":"c1","content":[{"type":"diff","path":"a","oldText":"o","newText":"n"}]}`
	u2, ok := decodeUpdate(json.RawMessage(tool))
	if !ok || len(u2.ToolContent) != 1 || u2.ToolContent[0].NewText != "n" {
		t.Fatalf("tool decode: %+v", u2)
	}
	if _, ok := decodeUpdate(json.RawMessage(`{}`)); ok {
		t.Fatal("empty update must be rejected")
	}
}

func TestIsUUID(t *testing.T) {
	if !isUUID(fakeCID) {
		t.Fatal("valid uuid rejected")
	}
	for _, bad := range []string{"", "abc", strings.ToUpper(fakeCID) + "x", "9f000000111122223333444444444444"} {
		if isUUID(bad) {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestClassifyStartErrorMentionsAppDataDir(t *testing.T) {
	msg := classifyStartError(errors.New("exit status 1"),
		"flag provided but not defined: -app-data-dir")
	if !strings.Contains(msg, "不支持 --app-data-dir") {
		t.Fatalf("got %q", msg)
	}
	// The downgrade path is gone: the only hint left is "upgrade agy".
	if msg != "当前 agy 版本不支持 --app-data-dir，桌面端数据源不可用，请升级 agy" {
		t.Fatalf("downgrade hint still offered: %q", msg)
	}
	msg = classifyStartError(os.ErrNotExist, "")
	if !strings.Contains(msg, "找不到 agy") {
		t.Fatalf("got %q", msg)
	}
	if !strings.Contains(ErrAuthRequired.Error(), "登录") {
		t.Fatal("auth hint lost")
	}
}

// agy ids session/request_permission with a string ("jetski-acp-front:2").
// Answering with anything but that exact id makes the front process drop the
// answer and the turn hangs until the bridge gives up on it.
func TestPermissionAnsweredWithTheAgentsOwnStringID(t *testing.T) {
	rec := newRecorder()
	m, _ := newTestManager(t, rec)
	m.opts.Env = append(m.opts.Env, "ACP_FAKE_MODE=strid")
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	if _, err := m.New(ctx, protocol.SourceDesktop, t.TempDir(), ""); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := m.Prompt(ctx, protocol.SourceDesktop, fakeCID, "你好", nil)
		done <- err
	}()
	perm := rec.waitFor(t, protocol.ServerPermissionRequest, 15*time.Second)
	if err := m.ResolvePermission(protocol.SourceDesktop, fakeCID, perm.Permission.ID, "allow_once"); err != nil {
		t.Fatalf("ResolvePermission: %v", err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Prompt: %v", err)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("the turn never finished: the answer did not echo the agent's own request id")
	}
}

var _ = fmt.Sprintf
