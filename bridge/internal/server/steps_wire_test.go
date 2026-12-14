package server

// The checklist on the wire, from the server's side: a subscribe replay and
// the history_sync that carries a desktop-side update_steps. The parsing and
// storage live in the acp package; these tests pin what actually leaves the
// socket.

import (
	"context"
	"encoding/json"
	"net/url"
	"strconv"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-android/shared/protocol"
)

// TestSubscribeReplaysSteps: a phone that opens a chat (or reconnects
// mid-turn) must get the todo bar without waiting for the next update_steps.
func TestSubscribeReplaysSteps(t *testing.T) {
	s := newTestServer(t)
	want := []protocol.TodoStep{
		{Title: "确认需求", Status: protocol.StepDone},
		{Title: "写代码", Status: protocol.StepInProgress},
	}
	s.engine.mu.Lock()
	s.engine.steps = want
	s.engine.mu.Unlock()

	wsURL, _ := url.Parse(s.ts.URL)
	wsURL.Scheme = "ws"
	wsURL.Path = "/api/v1/ws"
	h := signedWSHeader(s, wsURL)

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, wsURL.String(), &websocket.DialOptions{HTTPHeader: h})
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.CloseNow()

	read := func() protocol.ServerFrame {
		readCtx, readCancel := context.WithTimeout(ctx, 10*time.Second)
		defer readCancel()
		_, data, err := conn.Read(readCtx)
		if err != nil {
			t.Fatalf("ws read: %v", err)
		}
		var f protocol.ServerFrame
		if err := json.Unmarshal(data, &f); err != nil {
			t.Fatalf("ws frame: %v", err)
		}
		return f
	}
	b, _ := json.Marshal(protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	wctx, wcancel := context.WithTimeout(ctx, 5*time.Second)
	defer wcancel()
	if err := conn.Write(wctx, websocket.MessageText, b); err != nil {
		t.Fatalf("ws write: %v", err)
	}

	var got *protocol.ServerFrame
	for i := 0; i < 8; i++ {
		f := read()
		if f.Type == protocol.ServerStepsUpdate {
			got = &f
			break
		}
	}
	if got == nil {
		t.Fatal("subscribe did not replay the checklist")
	}
	if len(got.Steps) != len(want) || got.Steps[1].Status != protocol.StepInProgress || got.Steps[1].Title != "写代码" {
		t.Fatalf("replayed steps = %+v", got.Steps)
	}
	if got.CID != srvCID || got.Source != protocol.SourceDesktop {
		t.Fatalf("steps frame routing = %s/%s", got.Source, got.CID)
	}
}

// TestSubscribeWithoutStepsSendsNothing: no checklist means no frame — the
// phone must not see an empty bar appear and vanish.
func TestSubscribeWithoutStepsSendsNothing(t *testing.T) {
	s := newTestServer(t)
	wsURL, _ := url.Parse(s.ts.URL)
	wsURL.Scheme = "ws"
	wsURL.Path = "/api/v1/ws"
	h := signedWSHeader(s, wsURL)

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, wsURL.String(), &websocket.DialOptions{HTTPHeader: h})
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.CloseNow()
	b, _ := json.Marshal(protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	if err := conn.Write(ctx, websocket.MessageText, b); err != nil {
		t.Fatalf("ws write: %v", err)
	}
	for i := 0; i < 5; i++ {
		readCtx, readCancel := context.WithTimeout(ctx, 3*time.Second)
		_, data, err := conn.Read(readCtx)
		readCancel()
		if err != nil {
			return // nothing more arrived: exactly the point
		}
		var f protocol.ServerFrame
		if json.Unmarshal(data, &f) == nil && f.Type == protocol.ServerStepsUpdate {
			t.Fatalf("empty checklist replayed as a frame: %+v", f)
		}
	}
}

// TestHistorySyncFrameCarriesSteps: an update_steps the desktop app ran lands
// on disk, the watcher pushes a history_sync, and that frame carries the list
// so the phone converges even if it missed the live one.
func TestHistorySyncFrameCarriesSteps(t *testing.T) {
	s := newTestServer(t)
	s.engine.mu.Lock()
	s.engine.steps = []protocol.TodoStep{{Title: "第一步", Status: protocol.StepDone}}
	s.engine.timelineVersion = protocol.TimelineVersionTranscript
	s.engine.mu.Unlock()

	f := s.srv.historySyncFrame(protocol.SourceDesktop, srvCID,
		[]protocol.Message{{ID: "m2", Role: protocol.RoleTool, Seq: 2}}, 2, 0, false)
	if len(f.Steps) != 1 || f.Steps[0].Title != "第一步" {
		t.Fatalf("history_sync steps = %+v", f.Steps)
	}
	if f.TimelineVersion != protocol.TimelineVersionTranscript {
		t.Fatalf("timeline version = %d", f.TimelineVersion)
	}
	// And with no checklist the key stays out of the frame, so a phone on an
	// older build sees byte-identical traffic.
	s.engine.mu.Lock()
	s.engine.steps = nil
	s.engine.mu.Unlock()
	plain := s.srv.historySyncFrame(protocol.SourceDesktop, srvCID,
		[]protocol.Message{{ID: "m3", Role: protocol.RoleTool, Seq: 3}}, 3, 0, false)
	body, err := json.Marshal(plain)
	if err != nil {
		t.Fatal(err)
	}
	if json.Valid(body) && containsKey(body, "steps") {
		t.Fatalf("absent checklist leaked a steps key: %s", body)
	}
}

// signedWSHeader signs the websocket handshake the way the phone does.
func signedWSHeader(s *testServer, wsURL *url.URL) map[string][]string {
	h := make(map[string][]string)
	h[protocol.HeaderDeviceID] = []string{s.devID}
	ts := time.Now().Unix()
	nonce := "ws-steps-" + strconv.FormatInt(ts, 10)
	h[protocol.HeaderTime] = []string{strconv.FormatInt(ts, 10)}
	h[protocol.HeaderNonce] = []string{nonce}
	h[protocol.HeaderSign] = []string{protocol.SignRequest(s.key, "GET", wsURL.RequestURI(), ts, nonce, nil)}
	return h
}

func containsKey(body []byte, key string) bool {
	var m map[string]json.RawMessage
	if json.Unmarshal(body, &m) != nil {
		return false
	}
	_, ok := m[key]
	return ok
}
