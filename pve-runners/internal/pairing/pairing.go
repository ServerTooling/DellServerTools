// Package pairing is how the DellServerTools app gets to talk to the GitHub runner manager: the same
// scheme as the claude-rc agent (linux-agent/API.md, "Pairing" and "Signing"). `gh-runner-manager pair`
// prints a one-time 6-digit code; the app sends it with a random 32-byte secret, and from then on signs
// every request with HMAC-SHA256 over method, path, time, nonce and body. Only the app holding the
// secret can call the API; Tailscale carries the traffic, and the Tailscale owner check comes first.
package pairing

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"sync"
	"time"
)

const (
	CodeTTL      = 5 * time.Minute
	CodeTries    = 5
	Skew         = 60 * time.Second
	NonceTTL     = 130 * time.Second
	MaxNonces    = 20000
	PairsPerMin  = 5
	devicesFile  = "devices.json"
	pairCodeFile = "pair-code.json"
)

var (
	nameRe   = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}$`)
	secretRe = regexp.MustCompile(`^[0-9a-f]{64}$`)
	nonceRe  = regexp.MustCompile(`^[A-Za-z0-9_-]{16,64}$`)
	sigRe    = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// Error carries the API's error code (linux-agent/API.md) and HTTP status.
type Error struct {
	Status int
	Code   string
	Msg    string
}

func (e *Error) Error() string { return e.Msg }

func fail(status int, code, msg string) *Error { return &Error{status, code, msg} }

type Device struct {
	Secret string    `json:"secret"`
	Paired time.Time `json:"paired"`
}

type pairCode struct {
	Hash    string    `json:"hash"`
	Expires time.Time `json:"expires"`
	Tries   int       `json:"tries"`
}

// Store keeps paired devices and the pending code in Dir (mode 600 files). The code is a file so that
// the CLI can make one while the service checks it.
type Store struct {
	Dir string
	Now func() time.Time

	mu     sync.Mutex
	nonces map[string]time.Time
	pairs  []time.Time
}

func (s *Store) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Store) readJSON(name string, v any) error {
	b, err := os.ReadFile(filepath.Join(s.Dir, name))
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}

func (s *Store) writeJSON(name string, v any) error {
	if err := os.MkdirAll(s.Dir, 0o700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(s.Dir, "."+name+"-*")
	if err != nil {
		return err
	}
	if _, err := tmp.Write(b); err != nil {
		tmp.Close()
		os.Remove(tmp.Name())
		return err
	}
	if err := tmp.Close(); err != nil {
		os.Remove(tmp.Name())
		return err
	}
	return os.Rename(tmp.Name(), filepath.Join(s.Dir, name))
}

func hashCode(code string) string {
	sum := sha256.Sum256([]byte(code))
	return hex.EncodeToString(sum[:])
}

// NewCode replaces any pending code with a new one and returns it; it is only ever printed.
func (s *Store) NewCode() (string, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		return "", err
	}
	code := fmt.Sprintf("%06d", n.Int64())
	s.mu.Lock()
	defer s.mu.Unlock()
	return code, s.writeJSON(pairCodeFile, pairCode{Hash: hashCode(code), Expires: s.now().Add(CodeTTL)})
}

// Devices lists the paired device names.
func (s *Store) Devices() (map[string]Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.devices()
}

func (s *Store) devices() (map[string]Device, error) {
	ds := map[string]Device{}
	if err := s.readJSON(devicesFile, &ds); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	return ds, nil
}

// Names returns the paired device names, sorted.
func (s *Store) Names() ([]string, error) {
	ds, err := s.Devices()
	if err != nil {
		return nil, err
	}
	names := make([]string, 0, len(ds))
	for n := range ds {
		names = append(names, n)
	}
	sort.Strings(names)
	return names, nil
}

// Revoke removes a device; its next request is refused as unknown_device.
func (s *Store) Revoke(name string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	ds, err := s.devices()
	if err != nil {
		return false, err
	}
	if _, ok := ds[name]; !ok {
		return false, nil
	}
	delete(ds, name)
	return true, s.writeJSON(devicesFile, ds)
}

// Pair checks code and stores the device's secret. Pairing a known name again replaces its secret.
func (s *Store) Pair(name, secret, code string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	s.pairs = slices.DeleteFunc(s.pairs, func(t time.Time) bool { return now.Sub(t) > time.Minute })
	if len(s.pairs) >= PairsPerMin {
		return fail(http.StatusTooManyRequests, "rate_limited", "too many pairing requests; wait a minute")
	}
	s.pairs = append(s.pairs, now)
	if !nameRe.MatchString(name) {
		return fail(http.StatusBadRequest, "bad_name", "deviceName must be 1-64 letters, digits, space, . _ -")
	}
	if !secretRe.MatchString(secret) {
		return fail(http.StatusBadRequest, "bad_secret", "secret must be 64 lowercase hex characters")
	}
	var pc pairCode
	badCode := fail(http.StatusForbidden, "bad_code", "wrong, used or expired code; run gh-runner-manager pair again")
	if err := s.readJSON(pairCodeFile, &pc); err != nil || pc.Hash == "" || now.After(pc.Expires) || pc.Tries >= CodeTries {
		return badCode
	}
	if subtle.ConstantTimeCompare([]byte(hashCode(code)), []byte(pc.Hash)) != 1 {
		pc.Tries++
		_ = s.writeJSON(pairCodeFile, pc)
		return badCode
	}
	// Used once.
	_ = os.Remove(filepath.Join(s.Dir, pairCodeFile))
	ds, err := s.devices()
	if err != nil {
		return err
	}
	ds[name] = Device{Secret: secret, Paired: now.UTC()}
	return s.writeJSON(devicesFile, ds)
}

// Sign is the request signature for key (the secret's 32 bytes).
func Sign(key []byte, method, path, ts, nonce string, body []byte) string {
	sum := sha256.Sum256(body)
	m := hmac.New(sha256.New, key)
	m.Write([]byte(method + "\n" + path + "\n" + ts + "\n" + nonce + "\n" + hex.EncodeToString(sum[:])))
	return hex.EncodeToString(m.Sum(nil))
}

// Verify checks a signed request (r.RequestURI is the signed path) with its body already read, and
// returns the device name.
func (s *Store) Verify(r *http.Request, body []byte) (string, error) {
	dev, ts, nonce, sig := r.Header.Get("X-CC-Device"), r.Header.Get("X-CC-Timestamp"),
		r.Header.Get("X-CC-Nonce"), r.Header.Get("X-CC-Signature")
	if dev == "" || ts == "" || nonce == "" || sig == "" {
		return "", fail(http.StatusUnauthorized, "unsigned", "request is not signed; pair the app first")
	}
	ds, err := s.Devices()
	if err != nil {
		return "", err
	}
	d, ok := ds[dev]
	if !ok {
		return "", fail(http.StatusUnauthorized, "unknown_device", "this device is not paired; pair again")
	}
	sec, err := strconv.ParseInt(ts, 10, 64)
	if err != nil || !nonceRe.MatchString(nonce) || !sigRe.MatchString(sig) {
		return "", fail(http.StatusUnauthorized, "bad_signature", "malformed signing headers")
	}
	now := s.now()
	if d := now.Sub(time.Unix(sec, 0)); d > Skew || d < -Skew {
		return "", fail(http.StatusUnauthorized, "skew", "the phone's clock is more than 60 s off this PC's")
	}
	key, err := hex.DecodeString(d.Secret)
	if err != nil {
		return "", err
	}
	want := Sign(key, r.Method, r.RequestURI, ts, nonce, body)
	if subtle.ConstantTimeCompare([]byte(want), []byte(sig)) != 1 {
		return "", fail(http.StatusUnauthorized, "bad_signature", "wrong signature")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.nonces == nil {
		s.nonces = map[string]time.Time{}
	}
	k := dev + "\x00" + nonce
	if until, seen := s.nonces[k]; seen && now.Before(until) {
		return "", fail(http.StatusUnauthorized, "replay", "nonce already used")
	}
	if len(s.nonces) >= MaxNonces {
		for n, until := range s.nonces {
			if now.After(until) {
				delete(s.nonces, n)
			}
		}
		if len(s.nonces) >= MaxNonces {
			return "", fail(http.StatusTooManyRequests, "busy", "too many requests")
		}
	}
	s.nonces[k] = now.Add(NonceTTL)
	return dev, nil
}
