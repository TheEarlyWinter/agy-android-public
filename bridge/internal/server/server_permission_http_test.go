package server

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

// expireEngine answers every resolve the way the manager does once the card
// is gone (turn over, already answered, agent restarted).
type expireEngine struct{ *stubEngine }

func (e *expireEngine) ResolvePermission(src protocol.Source, cid, requestID, optionID string) error {
	return acp.ErrPendingExpired
}

// brokenEngine answers every resolve the way the manager does for an option
// id that is not on the card.
type brokenEngine struct{ *stubEngine }

func (e *brokenEngine) ResolvePermission(src protocol.Source, cid, requestID, optionID string) error {
	return errUnknownOption
}

type unknownOptionError struct{}

func (unknownOptionError) Error() string { return `未知的选项 "bogus"` }

var errUnknownOption = unknownOptionError{}

func resolvePath(cid, requestID string) string {
	return "/api/v1/sessions/" + cid + "/permissions/" + requestID + "/resolve"
}

func decodeError(t *testing.T, resp *http.Response) protocol.ErrorBody {
	t.Helper()
	defer resp.Body.Close()
	var eb protocol.ErrorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("decode error body: %v", err)
	}
	return eb
}

// TestResolvePermissionOverHTTP is the F6 bridge contract: the notification's
// two buttons post an option id and get exactly three answers — 200 resolved,
// 409 already gone, or a signed-request rejection.
func TestResolvePermissionOverHTTP(t *testing.T) {
	s := newTestServer(t)

	body := []byte(`{"source":"desktop","optionId":"allow_once"}`)
	resp := s.do("POST", resolvePath(srvCID, "p1"), body, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("resolve = %d (%s)", resp.StatusCode, decodeError(t, resp).Code)
	}
	var ok struct {
		OK       bool `json:"ok"`
		Resolved bool `json:"resolved"`
	}
	decodeBody(t, resp, &ok)
	if !ok.OK || !ok.Resolved {
		t.Fatalf("resolve body = %+v", ok)
	}
	s.engine.mu.Lock()
	resolved := append([]string(nil), s.engine.resolved...)
	left := len(s.engine.perm)
	s.engine.mu.Unlock()
	if len(resolved) != 1 || resolved[0] != "p1:allow_once" {
		t.Fatalf("engine resolved = %v", resolved)
	}
	if left != 0 {
		t.Fatalf("card still pending after resolve: %d", left)
	}
}

// A second tap on a notification whose card is already gone must say so with
// 409 already_resolved, not a generic failure: that is what tells the receiver
// to drop the notification instead of leaving a stale one behind.
func TestResolvePermissionAlreadyGoneIs409(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.Engine = &expireEngine{s.engine}

	resp := s.do("POST", resolvePath(srvCID, "p1"), []byte(`{"optionId":"allow_once"}`), nil)
	if resp.StatusCode != http.StatusConflict {
		t.Fatalf("expired resolve = %d", resp.StatusCode)
	}
	eb := decodeError(t, resp)
	if eb.Code != "already_resolved" {
		t.Fatalf("code = %q", eb.Code)
	}
	if eb.Error == "" {
		t.Fatal("409 carries no message")
	}
}

func TestResolvePermissionUnknownOptionIs400(t *testing.T) {
	s := newTestServer(t)
	s.srv.cfg.Engine = &brokenEngine{s.engine}

	resp := s.do("POST", resolvePath(srvCID, "p1"), []byte(`{"optionId":"bogus"}`), nil)
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad option = %d", resp.StatusCode)
	}
	if eb := decodeError(t, resp); eb.Code != "bad_option" {
		t.Fatalf("code = %q", eb.Code)
	}
}

func TestResolvePermissionRejectsBadInput(t *testing.T) {
	s := newTestServer(t)

	cases := []struct {
		name   string
		cid    string
		reqID  string
		body   string
		status int
		code   string
	}{
		{"bad cid", "not-a-uuid", "p1", `{"optionId":"allow_once"}`, http.StatusBadRequest, "bad_cid"},
		{"empty request id", srvCID, " ", `{"optionId":"allow_once"}`, http.StatusBadRequest, "bad_request"},
		{"empty option", srvCID, "p1", `{"optionId":"  "}`, http.StatusBadRequest, "bad_option"},
		{"bad json", srvCID, "p1", `{`, http.StatusBadRequest, "bad_json"},
		{"bad source", srvCID, "p1", `{"source":"cli","optionId":"allow_once"}`, http.StatusBadRequest, "bad_source"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			path := resolvePath(tc.cid, strings.TrimSpace(tc.reqID))
			if tc.name == "empty request id" {
				path = "/api/v1/sessions/" + srvCID + "/permissions/%20/resolve"
			}
			resp := s.do("POST", path, []byte(tc.body), nil)
			if resp.StatusCode != tc.status {
				t.Fatalf("status = %d, want %d", resp.StatusCode, tc.status)
			}
			if eb := decodeError(t, resp); eb.Code != tc.code {
				t.Fatalf("code = %q, want %q", eb.Code, tc.code)
			}
		})
	}
}

// Every new route must sit behind the signature middleware (protocol rule
// 0.1.3): an unsigned post is a 401, never a resolve.
func TestResolvePermissionRequiresSignature(t *testing.T) {
	s := newTestServer(t)
	before := len(s.engine.perm)

	resp, err := http.Post(s.ts.URL+resolvePath(srvCID, "p1"), "application/json",
		strings.NewReader(`{"optionId":"allow_once"}`))
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unsigned resolve = %d", resp.StatusCode)
	}
	if eb := decodeError(t, resp); eb.Code != "missing_signature" {
		t.Fatalf("code = %q", eb.Code)
	}
	s.engine.mu.Lock()
	after := len(s.engine.perm)
	s.engine.mu.Unlock()
	if after != before {
		t.Fatal("unsigned resolve reached the engine")
	}
}
