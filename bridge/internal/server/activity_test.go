package server

// Phase 10, step 10.1: GET /api/v1/activity and the cross-session reach of the
// inbox frames. The endpoint is behind the same signed middlewares as /meta, and
// the WS layer must let a phone subscribed to chat A still learn that chat B
// needs an approval (or had one resolved) — without ever leaking B's text
// stream into A.

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

const otherCID = "99999999-8888-7777-6666-555555555555"

// frameTypeNames is what the failure messages print: the frame types a socket
// actually received.
func frameTypeNames(frames []protocol.ServerFrame) []string {
	out := make([]string, 0, len(frames))
	for _, f := range frames {
		out = append(out, f.Type)
	}
	return out
}

// TestActivityEndpointRequiresSignature is the auth gate: no device headers, no
// inbox. Same middleware, same 401 shape as every other signed route.
func TestActivityEndpointRequiresSignature(t *testing.T) {
	s := newTestServer(t)

	resp, err := http.Get(s.ts.URL + "/api/v1/activity")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unsigned activity = %d, want 401", resp.StatusCode)
	}
	var eb protocol.ErrorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("error body: %v", err)
	}
	if eb.Code != "missing_signature" {
		t.Fatalf("error code = %q", eb.Code)
	}
}

// TestActivityEndpointEmptyInboxIsArrays pins the wire shape for a bridge with
// nothing outstanding: three empty arrays and the server clock, never null.
func TestActivityEndpointEmptyInboxIsArrays(t *testing.T) {
	s := newTestServer(t)
	resp := s.do(http.MethodGet, "/api/v1/activity", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d", resp.StatusCode)
	}
	body, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{`"permissions":[]`, `"questions":[]`, `"running":[]`, `"serverNowMs":`} {
		if !strings.Contains(string(body), want) {
			t.Fatalf("missing %s in %s", want, string(body))
		}
	}
	if strings.Contains(string(body), "null") {
		t.Fatalf("null leaked: %s", string(body))
	}
}

// TestActivityEndpointAggregatesBothSources is the real payload: a desktop
// approval, a CLI question and two running turns come back in one document.
func TestActivityEndpointAggregatesBothSources(t *testing.T) {
	s := newTestServer(t)
	s.engine.mu.Lock()
	s.engine.activity = protocol.ActivityResponse{
		Permissions: []protocol.PendingPermissionItem{{
			Source: protocol.SourceDesktop, CID: srvCID, SessionTitle: "装修主对话",
			Request: protocol.PermissionRequest{ID: "p-desk", Source: protocol.SourceDesktop, SessionID: srvCID,
				ToolName: "run_command", Command: "dir", AtMs: 1},
		}},
		Questions: []protocol.PendingQuestionItem{{
			Source: protocol.SourceDesktop, CID: otherCID, SessionTitle: "跑测试",
			Question: protocol.Question{ID: "q-other", Source: protocol.SourceDesktop, SessionID: otherCID,
				Question: "用哪个分支？", AtMs: 2},
		}},
		Running: []protocol.RunningSessionItem{
			{Source: protocol.SourceDesktop, CID: srvCID, Title: "装修主对话", StartedMs: 1000},
			{Source: protocol.SourceDesktop, CID: otherCID, Title: "跑测试", StartedMs: 2000},
		},
	}
	s.engine.mu.Unlock()

	before := time.Now().UnixMilli()
	var out protocol.ActivityResponse
	decodeBody(t, s.do(http.MethodGet, "/api/v1/activity", nil, nil), &out)
	if len(out.Permissions) != 1 || out.Permissions[0].Request.ID != "p-desk" {
		t.Fatalf("permissions = %+v", out.Permissions)
	}
	if out.Permissions[0].Source != protocol.SourceDesktop || out.Permissions[0].SessionTitle != "装修主对话" {
		t.Fatalf("permission identity lost: %+v", out.Permissions[0])
	}
	if len(out.Questions) != 1 || out.Questions[0].Source != protocol.SourceDesktop || out.Questions[0].CID != otherCID {
		t.Fatalf("questions = %+v", out.Questions)
	}
	if len(out.Running) != 2 {
		t.Fatalf("running = %+v", out.Running)
	}
	if out.ServerNowMs < before || out.ServerNowMs > time.Now().UnixMilli()+1 {
		t.Fatalf("serverNowMs = %d, want a fresh stamp", out.ServerNowMs)
	}
}

// TestInboxFramesPierceSubscriptionButStreamsDoNot is the WS contract: a phone
// subscribed to one chat still receives the other chat's approval cards and
// their resolutions (that is how the home badge and the "today" inbox stay
// live) while the other chat's text/thought/tool stream stays out of its socket.
func TestInboxFramesPierceSubscriptionButStreamsDoNot(t *testing.T) {
	s := newTestServer(t)
	watcher := newFakeClient(s.srv)
	s.srv.hub.add(watcher)
	defer s.srv.hub.remove(watcher)

	// It is watching srvCID only.
	watcher.mu.Lock()
	watcher.subs[string(protocol.SourceDesktop)+"|"+srvCID] = true
	watcher.mu.Unlock()

	// Work happens on another session of another source.
	perm := protocol.PermissionRequest{ID: "p-other", Source: protocol.SourceDesktop, SessionID: otherCID, ToolName: "run_command"}
	question := protocol.Question{ID: "q-other", Source: protocol.SourceDesktop, SessionID: otherCID, Question: "继续吗？"}
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerPermissionRequest, Source: protocol.SourceDesktop, CID: otherCID, Permission: &perm})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerQuestion, Source: protocol.SourceDesktop, CID: otherCID, Question: &question})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerPermissionResolved, Source: protocol.SourceDesktop, CID: otherCID,
		Permission: &protocol.PermissionRequest{ID: "p-other"}})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerQuestionResolved, Source: protocol.SourceDesktop, CID: otherCID,
		Question: &protocol.Question{ID: "q-other"}})

	// And so does the session's own streaming, which must NOT arrive.
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerTextDelta, Source: protocol.SourceDesktop, CID: otherCID, Delta: "秘密正文"})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerThoughtDelta, Source: protocol.SourceDesktop, CID: otherCID, Delta: "想法"})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerToolCall, Source: protocol.SourceDesktop, CID: otherCID,
		Message: &protocol.Message{ID: "m1", Role: protocol.RoleTool}})
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerTurnDone, Source: protocol.SourceDesktop, CID: otherCID})

	// Its own session's stream still arrives.
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerTextDelta, Source: protocol.SourceDesktop, CID: srvCID, Delta: "我的正文"})

	frames := drainFrames(watcher, 400*time.Millisecond)
	for _, typ := range []string{
		protocol.ServerPermissionRequest,
		protocol.ServerQuestion,
		protocol.ServerPermissionResolved,
		protocol.ServerQuestionResolved,
	} {
		got := framesOfType(frames, typ)
		if len(got) != 1 {
			t.Fatalf("%s did not pierce the subscription filter: %v", typ, frameTypeNames(frames))
		}
		if got[0].CID != otherCID {
			t.Fatalf("%s came from the wrong session: %+v", typ, got[0])
		}
	}
	for _, typ := range []string{
		protocol.ServerTextDelta + "/other",
		protocol.ServerThoughtDelta + "/other",
		protocol.ServerToolCall + "/other",
		protocol.ServerTurnDone + "/other",
	} {
		want := strings.Split(typ, "/")[0]
		for _, f := range framesOfType(frames, want) {
			if f.CID == otherCID {
				t.Fatalf("%s for a foreign session reached the socket: %+v", want, f)
			}
		}
	}
	var mine []protocol.ServerFrame
	for _, f := range framesOfType(frames, protocol.ServerTextDelta) {
		if f.CID == srvCID {
			mine = append(mine, f)
		}
	}
	if len(mine) != 1 || mine[0].Delta != "我的正文" {
		t.Fatalf("own session delta lost: %v", frameTypeNames(frames))
	}

	// A legacy phone (never subscribes) keeps receiving everything, so the
	// filter cannot silently starve older clients.
	legacy := newFakeClient(s.srv)
	s.srv.hub.add(legacy)
	defer s.srv.hub.remove(legacy)
	s.srv.hub.Emit(protocol.ServerFrame{Type: protocol.ServerTextDelta, Source: protocol.SourceDesktop, CID: otherCID, Delta: "谁都收"})
	if got := framesOfType(drainFrames(legacy, 200*time.Millisecond), protocol.ServerTextDelta); len(got) != 1 {
		t.Fatalf("legacy client starved: %v", frameTypeNames(got))
	}
}

// TestResolvedFrameClearsInboxBadge is the practical version of the above: the
// resolution frame a card's resolution emits carries every key the phone needs
// to retire the entry and drop the badge, and nothing else.
func TestResolvedFrameClearsInboxBadge(t *testing.T) {
	s := newTestServer(t)
	watcher := newFakeClient(s.srv)
	s.srv.hub.add(watcher)
	defer s.srv.hub.remove(watcher)

	s.srv.hub.Emit(protocol.ServerFrame{
		Type: protocol.ServerPermissionResolved, Source: protocol.SourceDesktop, CID: otherCID,
		Permission: &protocol.PermissionRequest{ID: "p-other"},
	})
	frames := framesOfType(drainFrames(watcher, 200*time.Millisecond), protocol.ServerPermissionResolved)
	if len(frames) != 1 {
		t.Fatalf("no resolved frame: %v", frameTypeNames(frames))
	}
	f := frames[0]
	if f.Permission == nil || f.Permission.ID != "p-other" {
		t.Fatalf("resolved frame lost the card id: %+v", f)
	}
	if f.Permission.Options != nil {
		t.Fatalf("a resolution must not carry options (it is not an approval): %+v", f.Permission)
	}
	if f.Source != protocol.SourceDesktop || f.CID != otherCID {
		t.Fatalf("resolved frame identity lost: %+v", f)
	}
}
