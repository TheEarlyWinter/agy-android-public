package auth

import (
	"bytes"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"agy-android/shared/protocol"
)

type fixture struct {
	store *Store
	dir   string
	clock time.Time
	devID string
	key   []byte
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{dir: t.TempDir(), clock: time.Unix(1_700_000_000, 0)}
	store, err := NewStore(f.dir)
	if err != nil {
		t.Fatalf("NewStore: %v", err)
	}
	store.SetClock(func() time.Time { return f.clock })
	f.store = store

	w, err := store.OpenWindow()
	if err != nil {
		t.Fatalf("OpenWindow: %v", err)
	}
	resp, err := store.Pair(protocol.PairRequest{Code: w.Code, DeviceName: "pixel-test"})
	if err != nil {
		t.Fatalf("Pair: %v", err)
	}
	secret, err := base64.RawURLEncoding.DecodeString(resp.DeviceSecret)
	if err != nil || len(secret) != 32 {
		t.Fatalf("secret must be 256 bits, got %d (%v)", len(secret), err)
	}
	f.devID = resp.DeviceID
	f.key = protocol.DeviceKey(secret)
	return f
}

// sign builds a request exactly the way the phone does.
func (f *fixture) sign(t *testing.T, method, path string, body []byte, ts int64, nonce string) *http.Request {
	t.Helper()
	r := httptest.NewRequest(method, path, bytes.NewReader(body))
	r.Header.Set(protocol.HeaderDeviceID, f.devID)
	r.Header.Set(protocol.HeaderTime, strconv.FormatInt(ts, 10))
	r.Header.Set(protocol.HeaderNonce, nonce)
	sig := protocol.SignRequest(f.key, method, r.URL.RequestURI(), ts, nonce, body)
	r.Header.Set(protocol.HeaderSign, sig)
	return r
}

func TestPairSingleUseAndCodeCheck(t *testing.T) {
	f := newFixture(t)

	// The window was consumed by the fixture's successful pair.
	if _, err := f.store.Pair(protocol.PairRequest{Code: "123456"}); !errors.Is(err, ErrNoWindow) {
		t.Fatalf("second pair without a window: got %v, want ErrNoWindow", err)
	}

	w, err := f.store.OpenWindow()
	if err != nil {
		t.Fatal(err)
	}
	if len(w.Code) != 6 {
		t.Fatalf("code must be 6 digits, got %q", w.Code)
	}
	if _, err := f.store.Pair(protocol.PairRequest{Code: "000000"}); !errors.Is(err, ErrBadCode) {
		if w.Code != "000000" {
			t.Fatalf("wrong code: got %v, want ErrBadCode", err)
		}
	}
	// A wrong code must not consume the window.
	if _, err := f.store.Pair(protocol.PairRequest{Code: w.Code, DeviceName: "ok"}); err != nil {
		t.Fatalf("correct code after a wrong one: %v", err)
	}
	if _, err := f.store.Pair(protocol.PairRequest{Code: w.Code}); !errors.Is(err, ErrNoWindow) {
		t.Fatalf("window must be single use: got %v", err)
	}
}

func TestVerifyValidRequest(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{"source":"cli"}`)
	r := f.sign(t, "POST", "/api/v1/sessions", body, f.clock.Unix(), "n-ok")
	dev, err := f.store.Verify(r, body)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if dev.ID != f.devID {
		t.Fatalf("wrong device %s", dev.ID)
	}
	if dev.LastSeenMs != f.clock.UnixMilli() {
		t.Fatalf("last seen not recorded")
	}
}

func TestVerifyRejectsTamperedBodyAndSignature(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{"source":"cli"}`)

	r := f.sign(t, "POST", "/api/v1/sessions", body, f.clock.Unix(), "n-1")
	if _, err := f.store.Verify(r, []byte(`{"source":"desktop"}`)); !errors.Is(err, ErrSignature) {
		t.Fatalf("tampered body: got %v, want ErrSignature", err)
	}

	r2 := f.sign(t, "POST", "/api/v1/sessions", body, f.clock.Unix(), "n-2")
	r2.Header.Set(protocol.HeaderSign, "00"+r2.Header.Get(protocol.HeaderSign)[2:])
	if _, err := f.store.Verify(r2, body); !errors.Is(err, ErrSignature) {
		t.Fatalf("tampered signature: got %v, want ErrSignature", err)
	}

	r3 := f.sign(t, "POST", "/api/v1/sessions", body, f.clock.Unix(), "n-3")
	r3.Header.Set(protocol.HeaderDeviceID, "dev_nope")
	if _, err := f.store.Verify(r3, body); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("unknown device: got %v, want ErrUnknownDevice", err)
	}

	r4 := httptest.NewRequest("GET", "/api/v1/meta", nil)
	if _, err := f.store.Verify(r4, nil); !errors.Is(err, ErrMissingHeaders) {
		t.Fatalf("missing headers: got %v", err)
	}
}

func TestVerifyRejectsExpiredTimestamp(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{}`)
	old := f.clock.Add(-31 * time.Second).Unix()
	r := f.sign(t, "POST", "/api/v1/meta", body, old, "n-old")
	if _, err := f.store.Verify(r, body); !errors.Is(err, ErrTimestamp) {
		t.Fatalf("31s old: got %v, want ErrTimestamp", err)
	}
	// Inside the window it must pass.
	r2 := f.sign(t, "POST", "/api/v1/meta", body, f.clock.Add(-29*time.Second).Unix(), "n-new")
	if _, err := f.store.Verify(r2, body); err != nil {
		t.Fatalf("29s old rejected: %v", err)
	}
	// A phone sending milliseconds is tolerated.
	r3 := f.sign(t, "POST", "/api/v1/meta", body, 0, "n-ms")
	// Re-sign manually with millisecond timestamp in the header.
	ms := f.clock.UnixMilli()
	sig := protocol.SignRequest(f.key, "POST", "/api/v1/meta", ms/1000, "n-ms", body)
	r3.Header.Set(protocol.HeaderTime, strconv.FormatInt(ms, 10))
	r3.Header.Set(protocol.HeaderSign, sig)
	if _, err := f.store.Verify(r3, body); err != nil {
		t.Fatalf("millisecond timestamp rejected: %v", err)
	}
}

func TestVerifyRejectsReplay(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{}`)
	r := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "same-nonce")
	if _, err := f.store.Verify(r, body); err != nil {
		t.Fatalf("first use: %v", err)
	}
	r2 := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "same-nonce")
	if _, err := f.store.Verify(r2, body); !errors.Is(err, ErrReplay) {
		t.Fatalf("replay: got %v, want ErrReplay", err)
	}
}

func TestRateLimitLocksThenRecovers(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{}`)

	// Five consecutive bad signatures from the same IP trip the lock.
	for i := 0; i < 5; i++ {
		r := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "bad-"+strconv.Itoa(i))
		r.Header.Set(protocol.HeaderSign, "deadbeef")
		if _, err := f.store.Verify(r, body); !errors.Is(err, ErrSignature) {
			t.Fatalf("attempt %d: got %v", i, err)
		}
	}
	good := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "good-after-lock")
	if _, err := f.store.Verify(good, body); !errors.Is(err, ErrLocked) {
		t.Fatalf("after 5 failures: got %v, want ErrLocked", err)
	}

	// The first backoff is one second.
	f.clock = f.clock.Add(1100 * time.Millisecond)
	good2 := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "good-after-backoff")
	if _, err := f.store.Verify(good2, body); err != nil {
		t.Fatalf("after backoff: %v", err)
	}
}

func TestRevokeKillsDeviceImmediately(t *testing.T) {
	f := newFixture(t)
	body := []byte(`{}`)
	if n, err := f.store.Revoke(f.devID); err != nil || n != 1 {
		t.Fatalf("revoke: n=%d err=%v", n, err)
	}
	r := f.sign(t, "GET", "/api/v1/meta", body, f.clock.Unix(), "after-revoke")
	if _, err := f.store.Verify(r, body); !errors.Is(err, ErrRevoked) {
		t.Fatalf("revoked device: got %v, want ErrRevoked", err)
	}
	// A second, independent store (the `revoke` subcommand) sees the same file.
	other, err := NewStore(f.dir)
	if err != nil {
		t.Fatal(err)
	}
	if d, ok := other.Get(f.devID); !ok || !d.Revoked {
		t.Fatal("revocation was not persisted")
	}
	if _, err := other.Revoke(f.devID); err == nil {
		t.Fatal("revoking an already revoked device should report nothing to do")
	}
	if _, err := other.Revoke("dev_missing"); err == nil {
		t.Fatal("unknown device should error")
	}
}

func TestPairFileFromCLI(t *testing.T) {
	dir := t.TempDir()
	if err := WritePairFile(dir, "654321", time.Now().Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	store, err := NewStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := store.Pair(protocol.PairRequest{Code: "654321", DeviceName: "cli-paired"})
	if err != nil {
		t.Fatalf("pair from CLI-written window: %v", err)
	}
	if resp.DeviceID == "" || resp.DeviceSecret == "" {
		t.Fatal("pair response incomplete")
	}
	if len(store.List()) != 1 {
		t.Fatal("paired device missing from the store")
	}
}
