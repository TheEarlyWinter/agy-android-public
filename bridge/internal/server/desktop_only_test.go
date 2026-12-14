package server

// Desktop-only regression tests: the retired cli source must be refused by
// every entry point (HTTP query, HTTP body, WebSocket frame), and an omitted
// source must fall back to desktop instead of erroring.

import (
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

// assertBadSource reads an error body and checks the 400/bad_source contract.
func assertBadSource(t *testing.T, resp *http.Response, where string) {
	t.Helper()
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("%s: status = %d, want 400", where, resp.StatusCode)
	}
	var eb protocol.ErrorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("%s: decode error body: %v", where, err)
	}
	if eb.Code != "bad_source" {
		t.Fatalf("%s: code = %q, want bad_source", where, eb.Code)
	}
	if eb.Error != "source 只能是 desktop" {
		t.Fatalf("%s: message = %q", where, eb.Error)
	}
}

// TestCLISourceRejectedOnHTTP guards the whole query/body surface: the source
// value the phone used to send must be a hard 400, never a silent desktop read.
func TestCLISourceRejectedOnHTTP(t *testing.T) {
	s := newTestServer(t)

	gets := []string{
		"/api/v1/sessions?source=cli",
		"/api/v1/sessions/" + srvCID + "/history?source=cli",
		"/api/v1/monitor/status?source=cli&cid=" + srvCID,
		"/api/v1/artifacts?source=cli&cid=" + srvCID,
		"/api/v1/artifacts/" + srvCID + "/shot.png?source=cli",
	}
	for _, p := range gets {
		assertBadSource(t, s.do("GET", p, nil, nil), p)
	}

	posts := []struct{ path, body string }{
		{"/api/v1/sessions", `{"source":"cli","cwd":"C:\\work"}`},
		{"/api/v1/sessions/" + srvCID + "/config?source=cli", `{"model":"gemini-4-neon"}`},
	}
	for _, p := range posts {
		assertBadSource(t, s.do("POST", p.path, []byte(p.body), nil), p.path)
	}

	// Nothing above may have reached the engine.
	s.engine.mu.Lock()
	prompts := append([]string(nil), s.engine.prompts...)
	s.engine.mu.Unlock()
	if len(prompts) != 0 {
		t.Fatalf("cli request reached the engine: %+v", prompts)
	}
}

// TestCLISourceRejectedOnWebSocket covers both socket frames that take a
// source: a subscribe (which would otherwise register an odd "cli|<cid>" key)
// and a prompt (which used to default to cli when source was empty).
func TestCLISourceRejectedOnWebSocket(t *testing.T) {
	s := newTestServer(t)
	c := newFakeClient(s.srv)

	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientSubscribe, Source: protocol.Source("cli"), CID: srvCID,
	})
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, Source: protocol.Source("cli"), CID: srvCID,
		Text: "你好", ClientMessageID: "phone-cli",
	})

	frames := drainFrames(c, 100*time.Millisecond)
	errs := framesOfType(frames, protocol.ServerError)
	if len(errs) != 2 {
		t.Fatalf("want 2 error frames (subscribe + prompt), got %+v", frames)
	}
	if errs[0].Error != "subscribe 缺少合法的 source/cid" {
		t.Fatalf("subscribe error = %q", errs[0].Error)
	}
	if errs[1].Error != "prompt 缺少合法的 source/cid" {
		t.Fatalf("prompt error = %q", errs[1].Error)
	}
	if len(c.subs) != 0 {
		t.Fatalf("subscribe registered keys: %+v", c.subs)
	}
	s.engine.mu.Lock()
	prompts := append([]string(nil), s.engine.prompts...)
	s.engine.mu.Unlock()
	if len(prompts) != 0 {
		t.Fatalf("cli prompt reached the engine: %+v", prompts)
	}
}

// TestMissingSourceDefaultsToDesktop pins the default that used to be cli.
func TestMissingSourceDefaultsToDesktop(t *testing.T) {
	s := newTestServer(t)

	resp := s.do("GET", "/api/v1/sessions", nil, nil)
	var list []protocol.SessionSummary
	decodeBody(t, resp, &list)
	if len(list) != 1 {
		t.Fatalf("sessions = %+v", list)
	}
	if list[0].Source != protocol.SourceDesktop {
		t.Fatalf("default source = %q, want desktop", list[0].Source)
	}

	// The same default must apply to a route that echoes the source back.
	resp = s.do("GET", "/api/v1/monitor/status?cid="+srvCID, nil, nil)
	var st protocol.MonitorStatus
	decodeBody(t, resp, &st)
	if st.Source != protocol.SourceDesktop {
		t.Fatalf("monitor default source = %q, want desktop", st.Source)
	}

	// An empty prompt source is filled with desktop, not cli.
	c := newFakeClient(s.srv)
	s.srv.dispatch(c, protocol.ClientFrame{
		Type: protocol.ClientPrompt, CID: srvCID, Text: "你好", ClientMessageID: "phone-default",
	})
	// PromptTurn runs on a goroutine so a slow agent cannot block the reader:
	// poll instead of reading the engine once.
	var prompts []string
	for i := 0; i < 100; i++ {
		s.engine.mu.Lock()
		prompts = append([]string(nil), s.engine.prompts...)
		s.engine.mu.Unlock()
		if len(prompts) > 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if len(prompts) != 1 || prompts[0] != "你好|0" {
		t.Fatalf("prompt with empty source did not reach the engine: %+v", prompts)
	}
	for _, f := range drainFrames(c, 50*time.Millisecond) {
		if f.Type == protocol.ServerError {
			t.Fatalf("empty source was rejected: %+v", f)
		}
	}
}
