package auth

import (
	"net/url"
	"strings"
	"testing"
)

func TestCanonicalFingerprint(t *testing.T) {
	hexFP := strings.Repeat("ab", 32)
	var pairs []string
	for i := 0; i < len(hexFP); i += 2 {
		pairs = append(pairs, hexFP[i:i+2])
	}
	coloned := strings.Join(pairs, ":")

	good := map[string]string{
		hexFP:                              "sha256:" + hexFP,
		"sha256:" + hexFP:                  "sha256:" + hexFP,
		"SHA256:" + strings.ToUpper(hexFP): "sha256:" + hexFP,
		"  " + hexFP + " ":                 "sha256:" + hexFP,
		coloned:                            "sha256:" + hexFP,
		"sha256:" + coloned:                "sha256:" + hexFP,
		strings.ToUpper(coloned):           "sha256:" + hexFP,
	}
	for in, want := range good {
		got, err := CanonicalFingerprint(in)
		if err != nil {
			t.Errorf("CanonicalFingerprint(%q): %v", in, err)
			continue
		}
		if got != want {
			t.Errorf("CanonicalFingerprint(%q) = %q, want %q", in, got, want)
		}
	}

	if got, err := CanonicalFingerprint(""); err != nil || got != "" {
		t.Errorf("empty = %q, %v; want %q, nil", got, err, "")
	}
	for _, bad := range []string{"sha256:", strings.Repeat("ab", 3), strings.Repeat("zz", 32), "sha256:" + hexFP + "0"} {
		if _, err := CanonicalFingerprint(bad); err == nil {
			t.Errorf("CanonicalFingerprint(%q) was accepted", bad)
		}
	}
}

func TestLeafFingerprint(t *testing.T) {
	// The SHA-256 of "abc", from the spec's own test vector.
	const want = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
	if got := LeafFingerprint([]byte("abc")); got != want {
		t.Errorf("LeafFingerprint(abc) = %q, want %q", got, want)
	}
}

func TestBaseURL(t *testing.T) {
	good := map[string]string{
		"1.2.3.4:30443":                 "http://1.2.3.4:30443",
		"https://1.2.3.4:30443":         "https://1.2.3.4:30443",
		"https://1.2.3.4:30443/":        "https://1.2.3.4:30443",
		"  http://192.168.1.5:18766/  ": "http://192.168.1.5:18766",
	}
	for in, want := range good {
		got, err := BaseURL(in)
		if err != nil || got != want {
			t.Errorf("BaseURL(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{"", "http://", "https://", "ftp://1.2.3.4", "://x"} {
		if got, err := BaseURL(bad); err == nil {
			t.Errorf("BaseURL(%q) = %q, want an error", bad, got)
		}
	}
}

// The URI carries all three things, and url.Values keeps the embedded URL
// intact: a public address with its own port must survive the round trip.
func TestPairURI(t *testing.T) {
	fp := "sha256:" + strings.Repeat("ab", 32)
	uri, err := PairURI("https://1.2.3.4:30443/", "123456", fp)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(uri, "agy://pair?") {
		t.Fatalf("uri %q", uri)
	}
	u, err := url.Parse(uri)
	if err != nil {
		t.Fatal(err)
	}
	if u.Scheme != "agy" || u.Host != "pair" {
		t.Errorf("scheme %q host %q", u.Scheme, u.Host)
	}
	q := u.Query()
	if q.Get("code") != "123456" {
		t.Errorf("code %q", q.Get("code"))
	}
	if q.Get("url") != "https://1.2.3.4:30443" {
		t.Errorf("url %q", q.Get("url"))
	}
	if q.Get("fp") != fp {
		t.Errorf("fp %q", q.Get("fp"))
	}

	// Without a fingerprint there is no fp parameter at all, so a phone on a
	// CA-signed line does not pin by accident.
	plain, err := PairURI("192.168.1.5:18766", "654321", "")
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(plain, "fp=") {
		t.Errorf("uri without a pin carries one: %q", plain)
	}
	if !strings.Contains(plain, "url=http%3A%2F%2F192.168.1.5%3A18766") {
		t.Errorf("url not encoded as expected: %q", plain)
	}

	// A fingerprint in openssl's colon form is written the canonical way.
	pairs := make([]string, 0, 32)
	raw := strings.Repeat("ab", 32)
	for i := 0; i < len(raw); i += 2 {
		pairs = append(pairs, raw[i:i+2])
	}
	canon, err := PairURI("https://1.2.3.4:30443", "111222", strings.Join(pairs, ":"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(canon, "fp=sha256%3A"+raw) {
		t.Errorf("colon form was not canonicalised: %q", canon)
	}
}

// The exact string the daemon prints for a pinned public line. The phone's
// own tests (android/internal/client/sign_test.go) parse this same literal,
// so a change on either side of the wire shows up as a failing test on that
// side.
func TestPairURIWireFormat(t *testing.T) {
	fp := "sha256:" + strings.Repeat("ab", 32)
	uri, err := PairURI("https://1.2.3.4:30443", "975310", fp)
	if err != nil {
		t.Fatal(err)
	}
	// url.Values escapes the ':' inside the value, so the pin travels as
	// sha256%3A…
	want := "agy://pair?code=975310&fp=sha256%3A" + strings.Repeat("ab", 32) +
		"&url=https%3A%2F%2F1.2.3.4%3A30443"
	if uri != want {
		t.Fatalf("uri\n got %q\nwant %q", uri, want)
	}
}

func TestPairURIRejectsBadInput(t *testing.T) {
	cases := []struct{ url, code, fp string }{
		{"http://", "123456", ""},          // no host
		{"https://1.2.3.4", "12345", ""},   // five digits
		{"https://1.2.3.4", "1234567", ""}, // seven
		{"https://1.2.3.4", "12a456", ""},  // not digits
		{"https://1.2.3.4", "123456", "sha256:zz"},
	}
	for _, c := range cases {
		if got, err := PairURI(c.url, c.code, c.fp); err == nil {
			t.Errorf("PairURI(%q, %q, %q) = %q, want an error", c.url, c.code, c.fp, got)
		}
	}
}
