package protocol

import (
	"bytes"
	"testing"
)

func TestSignRequestRoundTrip(t *testing.T) {
	secret := []byte("0123456789abcdef0123456789abcdef")
	key := DeviceKey(secret)

	body := []byte(`{"hello":"世界"}`)
	sig := SignRequest(key, "POST", "/api/v1/sessions?source=desktop", 1700000000, "nonce-1", body)
	if len(sig) != 64 {
		t.Fatalf("signature should be 64 hex chars, got %d", len(sig))
	}
	if !VerifySignature(key, "POST", "/api/v1/sessions?source=desktop", 1700000000, "nonce-1", body, sig) {
		t.Fatal("valid signature rejected")
	}
	// Any change in method, path, timestamp, nonce or body must fail.
	cases := []struct {
		name, method, path string
		ts                 int64
		nonce              string
		body               []byte
	}{
		{"method", "GET", "/api/v1/sessions?source=desktop", 1700000000, "nonce-1", body},
		{"path", "POST", "/api/v1/sessions/12345678-1111-2222-3333-444444444444/history?source=desktop", 1700000000, "nonce-1", body},
		{"timestamp", "POST", "/api/v1/sessions?source=desktop", 1700000001, "nonce-1", body},
		{"nonce", "POST", "/api/v1/sessions?source=desktop", 1700000000, "nonce-2", body},
		{"body", "POST", "/api/v1/sessions?source=desktop", 1700000000, "nonce-1", []byte(`{"hello":"世界!"}`)},
	}
	for _, c := range cases {
		if VerifySignature(key, c.method, c.path, c.ts, c.nonce, c.body, sig) {
			t.Errorf("%s change was not detected", c.name)
		}
	}
}

func TestDeviceKeyIsHashOfSecret(t *testing.T) {
	secret := bytes.Repeat([]byte{7}, 32)
	if string(DeviceKey(secret)) != DeviceSecretHash(secret) {
		t.Fatal("host must be able to verify with the stored hash")
	}
	if BodyDigest(nil) == "" {
		t.Fatal("empty body must still have a digest")
	}
}
