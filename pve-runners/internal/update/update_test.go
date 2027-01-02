package update

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type fixture struct {
	srv     *httptest.Server
	key     testKey
	files   map[string][]byte
	rels    []Release
	limited bool   // the API answers 403, as when GitHub's rate limit runs out
	refs    string // git's ref advertisement at github.com/<repo>.git/info/refs
	cmds    []string
	updater *Updater
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{key: ed25519Key(t), files: map[string][]byte{}}
	f.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/example/repo.git/info/refs" && r.URL.Query().Get("service") == "git-upload-pack" {
			_, _ = w.Write([]byte(f.refs))
			return
		}
		if rest, ok := strings.CutPrefix(r.URL.Path, "/example/repo/releases/download/"); ok {
			r.URL.Path = "/dl/" + rest
		}
		if strings.HasSuffix(r.URL.Path, "/releases") {
			if f.limited {
				http.Error(w, "rate limit exceeded", http.StatusForbidden)
				return
			}
			_ = json.NewEncoder(w).Encode(f.rels)
			return
		}
		b, ok := f.files[r.URL.Path]
		if !ok {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write(b)
	}))
	t.Cleanup(f.srv.Close)
	dir := t.TempDir()
	bin := filepath.Join(dir, "pve-runners")
	_ = os.WriteFile(bin, []byte("old-binary"), 0o755)
	f.updater = &Updater{Repo: "example/repo", APIBase: f.srv.URL, WebBase: f.srv.URL, HTTP: f.srv.Client(), Channel: "edge",
		Version: "pve-runners-build-1", GOARCH: "amd64", PublicKey: f.key.pub, BinPath: bin, StateDir: filepath.Join(dir, "state"),
		Now: func() time.Time { return time.Unix(1700000000, 0) },
		Exec: func(_ context.Context, name string, args ...string) error {
			f.cmds = append(f.cmds, name+" "+strings.Join(args, " "))
			return nil
		}}
	return f
}

// testKey is a signing key as a release workflow would use it, with its public half as hosts embed it.
type testKey struct {
	pub  string // base64 DER SPKI
	sign func([]byte) []byte
}

func ed25519Key(t *testing.T) testKey {
	t.Helper()
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(pub)
	return testKey{base64.StdEncoding.EncodeToString(der), func(b []byte) []byte { return ed25519.Sign(priv, b) }}
}

// rsaKey signs like `openssl dgst -sha256 -sign`: PKCS#1 v1.5 over SHA-256.
func rsaKey(t *testing.T, bits int) testKey {
	t.Helper()
	k, err := rsa.GenerateKey(rand.Reader, bits)
	if err != nil {
		t.Fatal(err)
	}
	der, _ := x509.MarshalPKIXPublicKey(&k.PublicKey)
	return testKey{base64.StdEncoding.EncodeToString(der), func(b []byte) []byte {
		h := sha256.Sum256(b)
		sig, err := rsa.SignPKCS1v15(rand.Reader, k, crypto.SHA256, h[:])
		if err != nil {
			t.Fatal(err)
		}
		return sig
	}}
}

// useKey signs later releases with k and makes the updater trust k.
func (f *fixture) useKey(k testKey) {
	f.key = k
	f.updater.PublicKey = k.pub
}

// publish adds a release with a correctly signed binary (or a tampered one).
func (f *fixture) publish(tag string, at int64, bin string, tamper bool) {
	sum := sha256.Sum256([]byte(bin))
	sums := fmt.Sprintf("%s  pve-runners-linux-amd64\n", hex.EncodeToString(sum[:]))
	sig := f.key.sign([]byte(sums))
	served := bin
	if tamper {
		served = bin + "evil"
	}
	base := "/dl/" + tag + "/"
	f.files[base+"pve-runners-linux-amd64"] = []byte(served)
	f.files[base+SumsAsset] = []byte(sums)
	f.files[base+SigAsset] = []byte(base64.StdEncoding.EncodeToString(sig))
	var assets []Asset
	for _, n := range []string{"pve-runners-linux-amd64", SumsAsset, SigAsset} {
		assets = append(assets, Asset{Name: n, URL: f.srv.URL + base + n})
	}
	f.rels = append(f.rels, Release{Tag: tag, Published: time.Unix(at, 0), Assets: assets})
}

func TestLatestPicksNewestOnChannel(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-2", 100, "b2", false)
	f.publish("pve-runners-v1.0.0", 50, "v1", false)
	f.publish("pve-runners-template-ubuntu-latest-20261010-1", 300, "img", false)
	f.publish("build-900", 400, "android", false) // the Android app's tags in the same repository
	f.publish("v9.0.0", 400, "android", false)
	f.publish("linux-agent-v1.1.0", 400, "agent", false)
	ctx := context.Background()
	r, err := f.updater.Latest(ctx)
	if err != nil || r == nil || r.Tag != "pve-runners-build-2" {
		t.Fatalf("edge: %+v %v", r, err)
	}
	f.updater.Channel = "stable"
	if r, _ := f.updater.Latest(ctx); r == nil || r.Tag != "pve-runners-v1.0.0" {
		t.Fatalf("stable: %+v", r)
	}
	f.updater.Version = "pve-runners-v1.0.0"
	if r, _ := f.updater.Latest(ctx); r != nil {
		t.Fatalf("already current, got %+v", r)
	}
	f.updater.Version = "dev"
	if r, _ := f.updater.Latest(ctx); r != nil {
		t.Fatal("dev builds must not update")
	}
}

func TestDateVersionsFollowTheOneDotVersions(t *testing.T) {
	tags := []string{"pve-runners-v1.0.5", "pve-runners-v2027.01.9", "pve-runners-v2027.01.10", "pve-runners-build-8"}
	for _, channel := range []string{"edge", "stable"} {
		if got := newestTag(tags, channel, nil); got != "pve-runners-v2027.01.10" {
			t.Fatalf("%s: got %q", channel, got)
		}
	}
	if got := newestTag(append(tags, "pve-runners-v2027.02.1"), "stable", nil); got != "pve-runners-v2027.02.1" {
		t.Fatalf("next month: got %q", got)
	}
}

// advertise renders tags the way git's smart-HTTP info/refs lists them (pkt-lines, peeled tags).
func advertise(tags ...string) string {
	sha := strings.Repeat("a", 40)
	out := "001e# service=git-upload-pack\n0000"
	for i, t := range tags {
		line := sha + " refs/tags/" + t
		if i == 0 {
			line += "\x00multi_ack side-band-64k"
		}
		out += fmt.Sprintf("%04x%s\n", len(line)+5, line)
		out += fmt.Sprintf("%04x%s\n", len(sha+" refs/tags/"+t+"^{}")+5, sha+" refs/tags/"+t+"^{}")
	}
	return out + "0000"
}

func TestLatestFallsBackToGitTagsWhenRateLimited(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-12", 100, "b12", false)
	f.limited = true
	// build-900/v9.0.0 are the Android app's, linux-agent-v… the agent's: never tool updates. Build
	// numbers compare as numbers (12 > 9).
	f.refs = advertise("build-900", "pve-runners-build-9", "pve-runners-build-12",
		"pve-runners-template-ubuntu-latest-20261010-1", "v9.0.0", "linux-agent-v1.1.0")
	ctx := context.Background()
	r, err := f.updater.Latest(ctx)
	if err != nil || r == nil || r.Tag != "pve-runners-build-12" {
		t.Fatalf("fallback: %+v %v", r, err)
	}
	bin, err := f.updater.Download(ctx, r)
	if err != nil || string(bin) != "b12" {
		t.Fatalf("download via website: %q %v", bin, err)
	}
	f.updater.Version = "pve-runners-build-12"
	if r, err := f.updater.Latest(ctx); r != nil || err != nil {
		t.Fatalf("already current: %+v %v", r, err)
	}
	// Versions compare as versions (1.10.0 > 1.9.0).
	f.refs = advertise("build-900", "pve-runners-build-9", "pve-runners-build-12", "pve-runners-v1.10.0",
		"pve-runners-v1.9.0", "v9.0.0")
	f.updater.Version, f.updater.Channel = "pve-runners-v1.9.0", "stable"
	if r, err := f.updater.Latest(ctx); err != nil || r == nil || r.Tag != "pve-runners-v1.10.0" {
		t.Fatalf("stable takes the highest version, never a build: %+v %v", r, err)
	}
	_ = os.MkdirAll(f.updater.StateDir, 0o755)
	_ = os.WriteFile(filepath.Join(f.updater.StateDir, "update-skip"), []byte("pve-runners-v1.10.0\n"), 0o644)
	f.updater.Version = "pve-runners-v1.8.0"
	if r, err := f.updater.Latest(ctx); err != nil || r == nil || r.Tag != "pve-runners-v1.9.0" {
		t.Fatalf("a skipped (rolled back) release is passed over: %+v %v", r, err)
	}
	// Edge prefers versions over builds: main numbers its releases vX.Y.Z since it stopped publishing
	// build-N, so a host still on a build moves to them.
	f.updater.Version, f.updater.Channel = "pve-runners-build-12", "edge"
	if r, err := f.updater.Latest(ctx); err != nil || r == nil || r.Tag != "pve-runners-v1.9.0" {
		t.Fatalf("edge takes the highest version over any build: %+v %v", r, err)
	}
	f.refs = advertise("build-900", "v9.0.0")
	f.updater.Version = "pve-runners-build-1"
	if _, err := f.updater.Latest(ctx); err == nil || !RateLimited(err) {
		t.Fatalf("no tool tags should fail and keep the 403: %v", err)
	}
}

func TestOnChannel(t *testing.T) {
	for _, c := range []struct {
		tag          string
		edge, stable bool
	}{
		{"pve-runners-build-7", true, false},
		{"pve-runners-v1.2.3", true, true},
		{"pve-runners-v1.2", false, false},
		{"pve-runners-build-", false, false},
		{"pve-runners-build-7x", false, false},
		{"pve-runners-template-ubuntu-latest-20261010-1", false, false},
		{"build-7", false, false}, // the Android app's
		{"v1.2.3", false, false},
		{"linux-agent-v1.1.0", false, false},
	} {
		if got := OnChannel(c.tag, "edge"); got != c.edge {
			t.Errorf("edge %s: %v", c.tag, got)
		}
		if got := OnChannel(c.tag, "stable"); got != c.stable {
			t.Errorf("stable %s: %v", c.tag, got)
		}
	}
}

func TestDownloadRejectsTamperingAndWrongKey(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-2", 100, "good", true)
	ctx := context.Background()
	r, _ := f.updater.Latest(ctx)
	if _, err := f.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "checksum mismatch") {
		t.Fatalf("tampered binary: %v", err)
	}
	other := newFixture(t)
	f.updater.PublicKey = other.key.pub
	if _, err := f.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "signature") {
		t.Fatalf("wrong key: %v", err)
	}
	f.updater.PublicKey = ""
	if _, err := f.updater.Download(ctx, r); err == nil {
		t.Fatal("no key must refuse")
	}
}

func TestRSASignedUpdateVerifiesAndInstalls(t *testing.T) {
	f := newFixture(t)
	f.useKey(rsaKey(t, 2048))
	f.publish("pve-runners-build-2", 100, "new-binary", false)
	ctx := context.Background()
	r, _ := f.updater.Latest(ctx)
	bin, err := f.updater.Download(ctx, r)
	if err != nil {
		t.Fatal(err)
	}
	if err := f.updater.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(f.updater.BinPath); string(b) != "new-binary" {
		t.Fatal("binary not swapped")
	}
}

func TestRSADownloadRefusesTamperingWrongKeyAndKeyTypeMix(t *testing.T) {
	ctx := context.Background()
	f := newFixture(t)
	f.useKey(rsaKey(t, 2048))
	f.publish("pve-runners-build-2", 100, "good", true)
	r, _ := f.updater.Latest(ctx)
	if _, err := f.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "checksum mismatch") {
		t.Fatalf("tampered binary: %v", err)
	}

	f = newFixture(t)
	f.useKey(rsaKey(t, 2048))
	f.publish("pve-runners-build-2", 100, "good", false)
	r, _ = f.updater.Latest(ctx)
	for name, pub := range map[string]string{
		"wrong RSA key":                     rsaKey(t, 2048).pub,
		"RSA signature against ed25519 key": ed25519Key(t).pub,
	} {
		f.updater.PublicKey = pub
		if _, err := f.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "signature") {
			t.Fatalf("%s: %v", name, err)
		}
	}

	// And the other way round: an ed25519-signed release against an RSA key.
	g := newFixture(t)
	g.publish("pve-runners-build-2", 100, "good", false)
	g.updater.PublicKey = rsaKey(t, 2048).pub
	r, _ = g.updater.Latest(ctx)
	if _, err := g.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "signature") {
		t.Fatalf("ed25519 signature against RSA key: %v", err)
	}
}

func TestParsePublicKey(t *testing.T) {
	if k, err := ParsePublicKey(ed25519Key(t).pub); err != nil {
		t.Fatalf("ed25519: %v", err)
	} else if _, ok := k.(ed25519.PublicKey); !ok {
		t.Fatalf("ed25519 parsed as %T", k)
	}
	if k, err := ParsePublicKey(" " + rsaKey(t, 2048).pub + "\n"); err != nil {
		t.Fatalf("RSA: %v", err)
	} else if _, ok := k.(*rsa.PublicKey); !ok {
		t.Fatalf("RSA parsed as %T", k)
	}
	ec, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	ecDER, _ := x509.MarshalPKIXPublicKey(&ec.PublicKey)
	for name, tc := range map[string]struct{ in, want string }{
		"empty":         {"", "no update signing key"},
		"not base64":    {"%%%", "update key"},
		"not a key":     {base64.StdEncoding.EncodeToString([]byte("nope")), "update key"},
		"short RSA key": {rsaKey(t, 1024).pub, "shorter than 2048"},
		"ECDSA key":     {base64.StdEncoding.EncodeToString(ecDER), "neither ed25519 nor RSA"},
	} {
		if _, err := ParsePublicKey(tc.in); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%s: %v, want %q", name, err, tc.want)
		}
	}
}

func TestInstallConfirmAndRollback(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-2", 100, "new-binary", false)
	ctx := context.Background()
	u := f.updater
	r, _ := u.Latest(ctx)
	bin, err := u.Download(ctx, r)
	if err != nil {
		t.Fatal(err)
	}
	if err := u.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(u.BinPath); string(b) != "new-binary" {
		t.Fatal("binary not swapped")
	}
	if b, _ := os.ReadFile(u.BinPath + ".prev"); string(b) != "old-binary" {
		t.Fatal("previous binary not kept")
	}
	want := []string{
		"systemctl stop pve-runners-update-verify.timer",
		"systemd-run --unit=pve-runners-update-verify --collect --on-active=90 " + u.BinPath + ".prev update verify pve-runners-build-2",
		"systemctl --no-block restart pve-runners.service",
	}
	if strings.Join(f.cmds, "|") != strings.Join(want, "|") {
		t.Fatalf("commands %q", f.cmds)
	}

	// Healthy new binary confirms: verifier then does nothing.
	if err := u.Confirm("pve-runners-build-2"); err != nil {
		t.Fatal(err)
	}
	if tag, err := u.Verify(ctx, "pve-runners-build-2"); err != nil || tag != "" {
		t.Fatalf("no rollback expected: %q %v", tag, err)
	}

	// Unhealthy: no confirm, verifier restores .prev and skips the tag.
	if err := u.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(u.BinPath+".prev", []byte("old-binary"), 0o755)
	tag, err := u.Verify(ctx, "pve-runners-build-2")
	if err != nil || tag != "pve-runners-build-2" {
		t.Fatalf("rollback: %q %v", tag, err)
	}
	if b, _ := os.ReadFile(u.BinPath); string(b) != "old-binary" {
		t.Fatal("not rolled back")
	}
	u.Version = "pve-runners-build-1"
	if r, _ := u.Latest(ctx); r != nil {
		t.Fatalf("a rolled-back build must be skipped, got %+v", r)
	}
}

// An update that starts inside the previous update's health window (the 2026-12-03 handover: build-51
// confirmed, pve-runners-build-1 found a minute later) must not be rolled back by that update's
// verifier, and a verifier that can't be scheduled must leave the running binary in place.
func TestUpdateInsidePreviousHealthWindow(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-2", 100, "new-binary", false)
	ctx := context.Background()
	u := f.updater
	r, _ := u.Latest(ctx)
	bin, err := u.Download(ctx, r)
	if err != nil {
		t.Fatal(err)
	}

	// The verifier of the update to pve-runners-build-1 fires after the next update was installed.
	if err := u.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	if f.cmds[0] != "systemctl stop pve-runners-update-verify.timer" {
		t.Fatalf("leftover verifier not stopped first: %q", f.cmds)
	}
	if tag, err := u.Verify(ctx, "pve-runners-build-1"); err != nil || tag != "" {
		t.Fatalf("another update's verifier rolled back: %q %v", tag, err)
	}
	if b, _ := os.ReadFile(u.BinPath); string(b) != "new-binary" || !u.Pending() {
		t.Fatal("the new update must stay installed and pending for its own verifier")
	}
	if err := u.Confirm("pve-runners-build-2"); err != nil {
		t.Fatal(err)
	}

	// systemd-run refuses: the running binary goes back and nothing stays pending.
	_ = os.WriteFile(u.BinPath, []byte("running-binary"), 0o755)
	u.Exec = func(_ context.Context, name string, args ...string) error {
		if name == "systemd-run" {
			return errors.New("unit already loaded")
		}
		return nil
	}
	if err := u.Install(ctx, r.Tag, bin); err == nil {
		t.Fatal("expected the verifier error")
	}
	if b, _ := os.ReadFile(u.BinPath); string(b) != "running-binary" {
		t.Fatalf("binary not restored: %q", b)
	}
	if u.Pending() {
		t.Fatal("pending left behind")
	}
}

// The committed release key is what every build embeds; it must stay a key hosts accept.
func TestCommittedReleaseKeyParses(t *testing.T) {
	b, err := os.ReadFile("../../packaging/update-key.pub")
	if err != nil {
		t.Fatal(err)
	}
	k, err := ParsePublicKey(string(b))
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := k.(*rsa.PublicKey); !ok {
		t.Fatalf("committed key is %T, want the app's RSA key", k)
	}
}

// The GitHub runner manager is a user service: the verifier and restart go to the user's systemd.
func TestInstallAsUserService(t *testing.T) {
	f := newFixture(t)
	f.publish("pve-runners-build-2", 100, "new-binary", false)
	ctx := context.Background()
	u := f.updater
	u.User, u.Unit = true, "gh-runner-manager.service"
	r, _ := u.Latest(ctx)
	bin, err := u.Download(ctx, r)
	if err != nil {
		t.Fatal(err)
	}
	if err := u.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	want := []string{
		"systemctl --user stop pve-runners-update-verify.timer",
		"systemd-run --user --unit=pve-runners-update-verify --collect --on-active=90 " + u.BinPath + ".prev update verify pve-runners-build-2",
		"systemctl --user --no-block restart gh-runner-manager.service",
	}
	if strings.Join(f.cmds, "|") != strings.Join(want, "|") {
		t.Fatalf("commands %q", f.cmds)
	}
}
