package update

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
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
	priv    ed25519.PrivateKey
	pubB64  string
	files   map[string][]byte
	rels    []Release
	limited bool   // the API answers 403, as when GitHub's rate limit runs out
	refs    string // git's ref advertisement at github.com/<repo>.git/info/refs
	cmds    []string
	updater *Updater
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(pub)
	f := &fixture{priv: priv, pubB64: base64.StdEncoding.EncodeToString(der), files: map[string][]byte{}}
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
		Version: "pve-runners-build-1", GOARCH: "amd64", PublicKey: f.pubB64, BinPath: bin, StateDir: filepath.Join(dir, "state"),
		Now: func() time.Time { return time.Unix(1700000000, 0) },
		Exec: func(_ context.Context, name string, args ...string) error {
			f.cmds = append(f.cmds, name+" "+strings.Join(args, " "))
			return nil
		}}
	return f
}

// publish adds a release with a correctly signed binary (or a tampered one).
func (f *fixture) publish(tag string, at int64, bin string, tamper bool) {
	sum := sha256.Sum256([]byte(bin))
	sums := fmt.Sprintf("%s  pve-runners-linux-amd64\n", hex.EncodeToString(sum[:]))
	sig := ed25519.Sign(f.priv, []byte(sums))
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
	// numbers compare as numbers (12 > 9), versions as versions.
	f.refs = advertise("build-900", "pve-runners-build-9", "pve-runners-build-12", "pve-runners-v1.10.0",
		"pve-runners-v1.9.0", "pve-runners-template-ubuntu-latest-20261010-1", "v9.0.0", "linux-agent-v1.1.0")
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
	f.refs = advertise("build-900", "v9.0.0")
	f.updater.Version, f.updater.Channel = "pve-runners-build-1", "edge"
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
	f.updater.PublicKey = other.pubB64
	if _, err := f.updater.Download(ctx, r); err == nil || !strings.Contains(err.Error(), "signature") {
		t.Fatalf("wrong key: %v", err)
	}
	f.updater.PublicKey = ""
	if _, err := f.updater.Download(ctx, r); err == nil {
		t.Fatal("no key must refuse")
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
		"systemd-run --unit=pve-runners-update-verify --collect --on-active=90 " + u.BinPath + ".prev update verify",
		"systemctl --no-block restart pve-runners.service",
	}
	if strings.Join(f.cmds, "|") != strings.Join(want, "|") {
		t.Fatalf("commands %q", f.cmds)
	}

	// Healthy new binary confirms: verifier then does nothing.
	if err := u.Confirm("pve-runners-build-2"); err != nil {
		t.Fatal(err)
	}
	if tag, err := u.Verify(ctx); err != nil || tag != "" {
		t.Fatalf("no rollback expected: %q %v", tag, err)
	}

	// Unhealthy: no confirm, verifier restores .prev and skips the tag.
	if err := u.Install(ctx, r.Tag, bin); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(u.BinPath+".prev", []byte("old-binary"), 0o755)
	tag, err := u.Verify(ctx)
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
