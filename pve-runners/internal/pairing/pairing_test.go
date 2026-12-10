package pairing

import (
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

// The test vectors of linux-agent/API.md; the app's ClaudeSigner tests the same ones.
func TestSignVectors(t *testing.T) {
	key := make([]byte, 32)
	key[31] = 1
	if got := Sign(key, "POST", "/api/v1/action", "1700000000", "0123456789abcdef0123456789abcdef",
		[]byte(`{"folder":"myproject","action":"start"}`)); got != "59d84bc5e6b63c56a772659ea718757221fa5c88feead674d89645d9fb387f5d" {
		t.Fatal(got)
	}
	if got := Sign(key, "GET", "/api/v1/info", "1700000000", "0123456789abcdef0123456789abcdef", nil); got != "6faa2cd1b0669e16284e2e914347f96ee5b49fed0d80e39e4dddd2034507c60e" {
		t.Fatal(got)
	}
}

func verr(_ string, err error) string { return code(err) }

func code(err error) string {
	var e *Error
	if errors.As(err, &e) {
		return e.Code
	}
	if err != nil {
		return err.Error()
	}
	return ""
}

const secret = "000000000000000000000000000000000000000000000000000000000000000a"

func TestPairOnceThenSign(t *testing.T) {
	now := time.Unix(1800000000, 0)
	s := &Store{Dir: t.TempDir(), Now: func() time.Time { return now }}
	c, err := s.NewCode()
	if err != nil || len(c) != 6 {
		t.Fatal(c, err)
	}
	if fi, _ := os.Stat(filepath.Join(s.Dir, pairCodeFile)); fi.Mode().Perm() != 0o600 {
		t.Fatalf("code file mode %v", fi.Mode())
	}
	if got := code(s.Pair("Pixel 9", strings.ToUpper(secret), c)); got != "bad_secret" {
		t.Fatal(got)
	}
	if got := code(s.Pair("-bad", secret, c)); got != "bad_name" {
		t.Fatal(got)
	}
	if err := s.Pair("Pixel 9", secret, c); err != nil {
		t.Fatal(err)
	}
	if got := code(s.Pair("Pixel 9", secret, c)); got != "rate_limited" && got != "bad_code" {
		t.Fatalf("a used code must not work again: %s", got)
	}

	sign := func(path, nonce string, at time.Time, body string) *httptestReq {
		key, _ := hex.DecodeString(secret)
		ts := strconv.FormatInt(at.Unix(), 10)
		r := httptest.NewRequest("PUT", path, strings.NewReader(body))
		r.Header.Set("X-CC-Device", "Pixel 9")
		r.Header.Set("X-CC-Timestamp", ts)
		r.Header.Set("X-CC-Nonce", nonce)
		r.Header.Set("X-CC-Signature", Sign(key, "PUT", path, ts, nonce, []byte(body)))
		return &httptestReq{r, []byte(body)}
	}
	ok := sign("/api/v1/settings?x=1", "nonce-000000000001", now, `{"values":{}}`)
	if dev, err := s.Verify(ok.r, ok.body); err != nil || dev != "Pixel 9" {
		t.Fatal(dev, err)
	}
	if got := verr(s.Verify(ok.r, ok.body)); got != "replay" {
		t.Fatal(got)
	}
	tampered := sign("/api/v1/settings", "nonce-000000000002", now, `{"values":{}}`)
	if got := verr(s.Verify(tampered.r, []byte(`{"values":{"x":"1"}}`))); got != "bad_signature" {
		t.Fatal(got)
	}
	old := sign("/api/v1/settings", "nonce-000000000003", now.Add(-2*time.Minute), "")
	if got := verr(s.Verify(old.r, old.body)); got != "skew" {
		t.Fatal(got)
	}
	if removed, err := s.Revoke("Pixel 9"); !removed || err != nil {
		t.Fatal(removed, err)
	}
	gone := sign("/api/v1/status", "nonce-000000000004", now, "")
	if got := verr(s.Verify(gone.r, gone.body)); got != "unknown_device" {
		t.Fatal(got)
	}
	r := httptest.NewRequest("GET", "/api/v1/status", nil)
	if got := verr(s.Verify(r, nil)); got != "unsigned" {
		t.Fatal(got)
	}
}

type httptestReq struct {
	r    *http.Request
	body []byte
}

func TestCodeIsBurntAfterFiveWrongTries(t *testing.T) {
	now := time.Unix(1800000000, 0)
	s := &Store{Dir: t.TempDir(), Now: func() time.Time { return now }}
	c, _ := s.NewCode()
	wrong := "000000"
	if c == wrong {
		wrong = "000001"
	}
	for i := 0; i < CodeTries; i++ {
		s.pairs = nil // stay under the rate limit
		if got := code(s.Pair("p", secret, wrong)); got != "bad_code" {
			t.Fatal(got)
		}
	}
	s.pairs = nil
	if got := code(s.Pair("p", secret, c)); got != "bad_code" {
		t.Fatalf("burnt code must not work: %s", got)
	}
	c, _ = s.NewCode()
	now = now.Add(CodeTTL + time.Second)
	if got := code(s.Pair("p", secret, c)); got != "bad_code" {
		t.Fatalf("expired code must not work: %s", got)
	}
}
