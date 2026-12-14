package protocol

// Device request signing, shared by the bridge and the phone so both sides
// derive the exact same bytes.
//
// Every request except /api/v1/health and the pairing window carries:
//
//	X-Device-Id  device id issued by POST /api/v1/pair
//	X-Timestamp  unix seconds
//	X-Nonce      random, unique per request
//	X-Signature  hex(HMAC-SHA256(deviceSecret, canonical))
//
// canonical = METHOD "\n" PATH_WITH_QUERY "\n" TIMESTAMP "\n" NONCE "\n" SHA256_HEX(body)
//
// The body of a WebSocket upgrade and of every GET is empty, so the last line
// is the SHA-256 of the empty string.

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"strconv"
)

// Signature headers.
const (
	HeaderDeviceID = "X-Device-Id"
	HeaderTime     = "X-Timestamp"
	HeaderNonce    = "X-Nonce"
	HeaderSign     = "X-Signature"
)

// SignatureWindow is how far a timestamp may be from the host clock.
const SignatureWindow int64 = 30

// BodyDigest is the hex SHA-256 of a request body.
func BodyDigest(body []byte) string {
	sum := sha256.Sum256(body)
	return hex.EncodeToString(sum[:])
}

// Canonical builds the signed string for one request.
func Canonical(method, pathWithQuery string, timestamp int64, nonce string, body []byte) string {
	return method + "\n" + pathWithQuery + "\n" + strconv.FormatInt(timestamp, 10) + "\n" + nonce + "\n" + BodyDigest(body)
}

// SignRequest returns the hex HMAC-SHA256 signature of one request.
func SignRequest(secret []byte, method, pathWithQuery string, timestamp int64, nonce string, body []byte) string {
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(Canonical(method, pathWithQuery, timestamp, nonce, body)))
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifySignature compares a candidate hex signature with the expected one in
// constant time.
func VerifySignature(secret []byte, method, pathWithQuery string, timestamp int64, nonce string, body []byte, signature string) bool {
	expected := SignRequest(secret, method, pathWithQuery, timestamp, nonce, body)
	return hmac.Equal([]byte(expected), []byte(signature))
}

// DeviceSecretHash is what the host stores instead of the secret itself.
func DeviceSecretHash(secret []byte) string {
	sum := sha256.Sum256(secret)
	return hex.EncodeToString(sum[:])
}

// DeviceKey is the HMAC key both sides use.
//
// Pairing hands the phone a 256-bit secret; the phone derives this key once and
// keeps only the key, so a phone backup never exposes the secret itself. The
// host stores hex(SHA-256(secret)), which is exactly this string, so both sides
// end up holding the same bytes as the HMAC key.
func DeviceKey(secret []byte) []byte {
	return []byte(DeviceSecretHash(secret))
}
