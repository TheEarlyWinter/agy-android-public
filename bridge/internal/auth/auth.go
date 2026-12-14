// Package auth implements device pairing and request signing for agy-bridge.
//
// The host never stores a device secret: it stores SHA-256 of it. Every
// request must be signed with HMAC-SHA256 over a canonical string that binds
// method, path, timestamp, nonce and body, so replaying or editing a captured
// request fails. Pairing is a 60-second, single-use 6-digit code.
package auth

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"agy-android/shared/protocol"
)

// Sentinel failures. The server maps them to status codes; the phone shows the
// Chinese message.
var (
	ErrMissingHeaders = errors.New("缺少设备签名请求头")
	ErrUnknownDevice  = errors.New("设备未配对")
	ErrRevoked        = errors.New("设备已被吊销")
	ErrTimestamp      = errors.New("请求时间戳超出 ±30 秒窗口")
	ErrReplay         = errors.New("请求 nonce 已被使用（重放）")
	ErrSignature      = errors.New("设备签名校验失败")
	ErrLocked         = errors.New("失败次数过多，已临时锁定")
	ErrBadCode        = errors.New("配对码错误或已过期")
	ErrNoWindow       = errors.New("当前没有打开的配对窗口，请在电脑上执行 agy-bridge pair")
)

// PairWindowTTL is how long a pairing code lives.
const PairWindowTTL = 60 * time.Second

// PairFileName is the state file the `pair` subcommand writes and the running
// daemon consumes. The CLI and the daemon never need a shared port.
const PairFileName = "pair.json"

// Device is one paired phone.
type Device struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	SecretHash  string `json:"secretHash"` // hex SHA-256 of the 256-bit secret
	CreatedAtMs int64  `json:"createdAtMs"`
	LastSeenMs  int64  `json:"lastSeenMs,omitempty"`
	Revoked     bool   `json:"revoked,omitempty"`
}

// pairFile is the on-disk shape of an open pairing window.
type pairFile struct {
	Code        string `json:"code"`
	ExpiresAtMs int64  `json:"expiresAtMs"`
}

// Window is an open pairing window as returned to the CLI.
type Window struct {
	Code        string
	ExpiresAtMs int64
}

// Expired reports whether the window has run out at t.
func (w Window) Expired(t time.Time) bool { return t.UnixMilli() >= w.ExpiresAtMs }

type failState struct {
	fails       int
	lockedUntil time.Time
}

// Store owns devices, nonces and the pairing window.
type Store struct {
	dir  string
	path string

	mu      sync.Mutex
	devices map[string]*Device
	nonces  map[string]int64 // nonce -> expiry unix ms
	fails   map[string]*failState
	window  *pairFile
	mtime   time.Time
	savedAt time.Time

	now      func() time.Time
	window30 time.Duration
	maxFails int
}

// NewStore loads (or creates) the device store under dir.
func NewStore(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	s := &Store{
		dir:      dir,
		path:     filepath.Join(dir, "devices.json"),
		devices:  map[string]*Device{},
		nonces:   map[string]int64{},
		fails:    map[string]*failState{},
		now:      time.Now,
		window30: time.Duration(protocol.SignatureWindow) * time.Second,
		maxFails: 5,
	}
	if err := s.reload(); err != nil {
		return nil, err
	}
	return s, nil
}

// SetClock replaces the clock (tests).
func (s *Store) SetClock(now func() time.Time) {
	s.mu.Lock()
	s.now = now
	s.mu.Unlock()
}

func (s *Store) reload() error {
	b, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var list []*Device
	if err := json.Unmarshal(b, &list); err != nil {
		return fmt.Errorf("devices.json: %w", err)
	}
	s.devices = make(map[string]*Device, len(list))
	for _, d := range list {
		s.devices[d.ID] = d
	}
	if st, err := os.Stat(s.path); err == nil {
		s.mtime = st.ModTime()
	}
	return nil
}

// maybeReload picks up edits made by the `revoke` subcommand.
func (s *Store) maybeReload() {
	st, err := os.Stat(s.path)
	if err != nil {
		return
	}
	if st.ModTime().After(s.mtime) {
		_ = s.reload()
	}
}

func (s *Store) persist() error {
	list := make([]*Device, 0, len(s.devices))
	for _, d := range s.devices {
		list = append(list, d)
	}
	b, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, s.path); err != nil {
		return err
	}
	if st, err := os.Stat(s.path); err == nil {
		s.mtime = st.ModTime()
	}
	return nil
}

// OpenWindow creates a fresh 6-digit pairing code valid for 60 seconds and
// writes it where the daemon looks for it. The code is what the user types (or
// scans) on the phone.
func (s *Store) OpenWindow() (Window, error) {
	code, err := randomDigits(6)
	if err != nil {
		return Window{}, err
	}
	w := pairFile{Code: code, ExpiresAtMs: s.now().Add(PairWindowTTL).UnixMilli()}
	if err := WritePairFile(s.dir, w.Code, time.UnixMilli(w.ExpiresAtMs)); err != nil {
		return Window{}, err
	}
	s.mu.Lock()
	s.window = &w
	s.mu.Unlock()
	return Window{Code: w.Code, ExpiresAtMs: w.ExpiresAtMs}, nil
}

// WritePairFile writes an open pairing window to dir/pair.json atomically.
func WritePairFile(dir, code string, expiresAt time.Time) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	b, err := json.Marshal(pairFile{Code: code, ExpiresAtMs: expiresAt.UnixMilli()})
	if err != nil {
		return err
	}
	tmp := filepath.Join(dir, PairFileName+".tmp")
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, filepath.Join(dir, PairFileName))
}

// The text the phone scans is PairURI (pair.go): a scheme of its own, the
// address, the code and the optional certificate fingerprint. The first
// release's `agy-bridge://pair?host=…&code=…` is still accepted by the phone
// (client.ParsePairText), but the daemon only ever prints the new form.

// currentWindow returns the live pairing window, consuming an expired one.
func (s *Store) currentWindow() *pairFile {
	nowMs := s.now().UnixMilli()
	if s.window != nil {
		if s.window.ExpiresAtMs > nowMs {
			return s.window
		}
		s.window = nil
	}
	b, err := os.ReadFile(filepath.Join(s.dir, PairFileName))
	if err != nil {
		return nil
	}
	var w pairFile
	if json.Unmarshal(b, &w) != nil || w.ExpiresAtMs <= nowMs || len(w.Code) != 6 {
		return nil
	}
	s.window = &w
	return &w
}

// Pair consumes the open window and mints a device. The secret is returned to
// the caller once and never stored.
func (s *Store) Pair(req protocol.PairRequest) (protocol.PairResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maybeReload()

	w := s.currentWindow()
	if w == nil {
		return protocol.PairResponse{}, ErrNoWindow
	}
	if subtle.ConstantTimeCompare([]byte(strings.TrimSpace(req.Code)), []byte(w.Code)) != 1 {
		return protocol.PairResponse{}, ErrBadCode
	}

	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		return protocol.PairResponse{}, err
	}
	idBytes := make([]byte, 12)
	if _, err := rand.Read(idBytes); err != nil {
		return protocol.PairResponse{}, err
	}
	name := strings.TrimSpace(req.DeviceName)
	if name == "" {
		name = "Android"
	}
	if len(name) > 64 {
		name = name[:64]
	}
	dev := &Device{
		ID:          "dev_" + hex.EncodeToString(idBytes),
		Name:        name,
		SecretHash:  protocol.DeviceSecretHash(secret), // == string(protocol.DeviceKey(secret))
		CreatedAtMs: s.now().UnixMilli(),
	}
	s.devices[dev.ID] = dev
	if err := s.persist(); err != nil {
		delete(s.devices, dev.ID)
		return protocol.PairResponse{}, err
	}

	// Single use: the window dies with the first successful pair.
	s.window = nil
	_ = os.Remove(filepath.Join(s.dir, PairFileName))

	return protocol.PairResponse{
		DeviceID:     dev.ID,
		DeviceSecret: base64.RawURLEncoding.EncodeToString(secret),
	}, nil
}

// Verify authenticates one HTTP request.
func (s *Store) Verify(r *http.Request, body []byte) (*Device, error) {
	ip := clientIP(r)
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maybeReload()

	now := s.now()
	if f := s.fails[ip]; f != nil && now.Before(f.lockedUntil) {
		return nil, ErrLocked
	}

	dev, err := s.verifyLocked(r, body, now)
	if err != nil {
		s.noteFailure(ip, now)
		return nil, err
	}
	if f := s.fails[ip]; f != nil {
		f.fails = 0
	}
	dev.LastSeenMs = now.UnixMilli()
	// Re-persist lazily: last-seen churn every request would rewrite the file
	// constantly, so only flush every couple of minutes.
	if now.Sub(s.savedAt) > 2*time.Minute {
		_ = s.persist()
		s.savedAt = now
	}
	return dev, nil
}

func (s *Store) verifyLocked(r *http.Request, body []byte, now time.Time) (*Device, error) {
	id := r.Header.Get(protocol.HeaderDeviceID)
	tsRaw := r.Header.Get(protocol.HeaderTime)
	nonce := r.Header.Get(protocol.HeaderNonce)
	sig := r.Header.Get(protocol.HeaderSign)
	if id == "" || tsRaw == "" || nonce == "" || sig == "" {
		return nil, ErrMissingHeaders
	}
	if len(nonce) > 128 {
		return nil, ErrSignature
	}
	dev, ok := s.devices[id]
	if !ok {
		return nil, ErrUnknownDevice
	}
	if dev.Revoked {
		return nil, ErrRevoked
	}

	var ts int64
	if _, err := fmt.Sscanf(tsRaw, "%d", &ts); err != nil {
		return nil, ErrTimestamp
	}
	// A phone with a badly skewed clock sends milliseconds; accept that too.
	if ts > 1e12 {
		ts /= 1000
	}
	skew := now.Unix() - ts
	if skew < 0 {
		skew = -skew
	}
	if skew > int64(s.window30.Seconds()) {
		return nil, ErrTimestamp
	}

	if exp, seen := s.nonces[nonce]; seen && exp > now.UnixMilli() {
		return nil, ErrReplay
	}
	s.pruneNonces(now)

	if !verifyWithStoredKey(dev.SecretHash, r, body, ts, nonce, sig) {
		return nil, ErrSignature
	}

	s.nonces[nonce] = now.Add(2 * s.window30).UnixMilli()
	return dev, nil
}

// verifyWithStoredKey checks the signature against the only key material the
// host keeps: hex(SHA-256(secret)). The phone derives the same string once
// after pairing and signs with it, so the raw secret never rests on the host
// and never travels again. See protocol.DeviceKey.
func verifyWithStoredKey(storedKey string, r *http.Request, body []byte, ts int64, nonce, sig string) bool {
	path := r.URL.RequestURI()
	if path == "" {
		path = r.URL.Path
	}
	return protocol.VerifySignature([]byte(storedKey), r.Method, path, ts, nonce, body, sig)
}

func (s *Store) noteFailure(ip string, now time.Time) {
	f := s.fails[ip]
	if f == nil {
		f = &failState{}
		s.fails[ip] = f
	}
	f.fails++
	if f.fails >= s.maxFails {
		// Exponential backoff after the fifth consecutive failure:
		// 1s, 2s, 4s ... capped at 5 minutes.
		exp := f.fails - s.maxFails
		if exp > 8 {
			exp = 8
		}
		backoff := time.Second << exp
		if backoff > 5*time.Minute {
			backoff = 5 * time.Minute
		}
		f.lockedUntil = now.Add(backoff)
	}
}

func (s *Store) pruneNonces(now time.Time) {
	if len(s.nonces) < 1024 {
		return
	}
	nowMs := now.UnixMilli()
	for k, exp := range s.nonces {
		if exp <= nowMs {
			delete(s.nonces, k)
		}
	}
}

// Revoke marks one device dead, or all of them.
func (s *Store) Revoke(id string) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maybeReload()
	n := 0
	for did, d := range s.devices {
		if id != "" && did != id {
			continue
		}
		if !d.Revoked {
			d.Revoked = true
			n++
		}
	}
	if n == 0 {
		if id != "" {
			return 0, fmt.Errorf("没有找到设备 %s", id)
		}
		return 0, nil
	}
	return n, s.persist()
}

// List returns the paired devices, newest first-ish (stable by creation).
func (s *Store) List() []Device {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maybeReload()
	out := make([]Device, 0, len(s.devices))
	for _, d := range s.devices {
		out = append(out, *d)
	}
	return out
}

// Get returns one device by id.
func (s *Store) Get(id string) (Device, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maybeReload()
	d, ok := s.devices[id]
	if !ok {
		return Device{}, false
	}
	return *d, true
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func randomDigits(n int) (string, error) {
	max := new(big.Int).Exp(big.NewInt(10), big.NewInt(int64(n)), nil)
	v, err := rand.Int(rand.Reader, max)
	if err != nil {
		return "", err
	}
	s := v.String()
	for len(s) < n {
		s = "0" + s
	}
	return s, nil
}
