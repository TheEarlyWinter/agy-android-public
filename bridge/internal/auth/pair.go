package auth

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"strings"
)

// FingerprintPrefix is the only algorithm a pinned line may name: the
// SHA-256 of the leaf certificate's DER bytes.
const FingerprintPrefix = "sha256:"

// CanonicalFingerprint reads what a person pastes — "sha256:<hex>", the bare
// 64 hex, or the colon-separated form `openssl` prints — and returns the one
// spelling the pairing URI uses: "sha256:" and lowercase hex. "" stays ""
// (no fingerprint), and anything else is an error, because a typo in a pin
// must not be turned into a line that "does not connect" later.
func CanonicalFingerprint(s string) (string, error) {
	v := strings.ToLower(strings.TrimSpace(s))
	if v == "" {
		return "", nil
	}
	v = strings.TrimPrefix(v, FingerprintPrefix)
	v = strings.NewReplacer(":", "", " ", "", "-", "", "\t", "").Replace(v)
	if len(v) != 64 {
		return "", fmt.Errorf("TLS 指纹要是 64 位十六进制（sha256:<hex>），现在是 %d 位", len(v))
	}
	if _, err := hex.DecodeString(v); err != nil {
		return "", fmt.Errorf("TLS 指纹不是十六进制：%w", err)
	}
	return FingerprintPrefix + v, nil
}

// LeafFingerprint is the fingerprint of a certificate's DER bytes, in the
// form CanonicalFingerprint returns. It is what `pair -fp` should be given.
func LeafFingerprint(der []byte) string {
	sum := sha256.Sum256(der)
	return FingerprintPrefix + hex.EncodeToString(sum[:])
}

// BaseURL trims a URL the way the phone's routes are kept: a scheme added
// when it is missing, no trailing slash, and http:// refused only when the
// host is missing too.
func BaseURL(s string) (string, error) {
	v := strings.TrimSpace(s)
	if v == "" {
		return "", errors.New("地址是空的")
	}
	if !strings.Contains(v, "://") {
		v = "http://" + v
	}
	if v != "http://" && v != "https://" {
		v = strings.TrimRight(v, "/")
	}
	u, err := url.Parse(v)
	if err != nil {
		return "", fmt.Errorf("地址解析不了：%w", err)
	}
	if (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return "", fmt.Errorf("地址要像 https://1.2.3.4:30443 或 192.168.1.5:18766，现在给的是 %q", s)
	}
	return v, nil
}

// PairURI is what `pair -qr` encodes and what the phone decodes in one go:
// where the host is, the one-time code, and — for the self-signed public
// line — the certificate to pin.
//
//	agy://pair?url=<encoded>&code=<6 digits>[&fp=sha256:<hex>]
//
// url is percent-encoded by url.Values, so a URL that carries its own query
// survives the round trip.
func PairURI(baseURL, code, fingerprint string) (string, error) {
	base, err := BaseURL(baseURL)
	if err != nil {
		return "", err
	}
	if len(code) != 6 || strings.Trim(code, "0123456789") != "" {
		return "", fmt.Errorf("配对码要是 6 位数字，现在给的是 %q", code)
	}
	fp, err := CanonicalFingerprint(fingerprint)
	if err != nil {
		return "", err
	}
	q := url.Values{}
	q.Set("url", base)
	q.Set("code", code)
	if fp != "" {
		q.Set("fp", fp)
	}
	return "agy://pair?" + q.Encode(), nil
}
