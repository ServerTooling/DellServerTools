package setup

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pairing"
)

const owner = "owner@example.com"

func signedServer(t *testing.T) (*Server, *httptest.Server, *pairing.Store) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.yaml")
	cfg := config.InitialPC("mypc")
	cfg.Targets = []config.Target{{Org: "example-org", AppID: 1, InstallationID: 2, Pools: []string{"default"}}}
	if err := cfg.Save(path); err != nil {
		t.Fatal(err)
	}
	cfg, err := config.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	store := &pairing.Store{Dir: filepath.Join(dir, "devices")}
	s, _ := NewServer(cfg, path)
	s.Service = &Service{SecretDir: dir, Signed: store,
		Owner: func(context.Context) (string, error) { return "OWNER@example.com", nil },
		Info:  func() map[string]any { return map[string]any{"version": "test"} }}
	srv := httptest.NewServer(s.Handler())
	t.Cleanup(srv.Close)
	return s, srv, store
}

type signer struct {
	name string
	key  []byte
	n    int
}

func (sg *signer) do(t *testing.T, srv *httptest.Server, method, path, login string, body any) (int, []byte) {
	t.Helper()
	var b []byte
	if body != nil {
		b, _ = json.Marshal(body)
	}
	req, _ := http.NewRequest(method, srv.URL+path, bytes.NewReader(b))
	if login != "" {
		req.Header.Set("Tailscale-User-Login", login)
	}
	if sg != nil {
		sg.n++
		ts, nonce := strconv.FormatInt(time.Now().Unix(), 10), "nonce-"+strings.Repeat("0", 10)+strconv.Itoa(sg.n)
		req.Header.Set("X-CC-Device", sg.name)
		req.Header.Set("X-CC-Timestamp", ts)
		req.Header.Set("X-CC-Nonce", nonce)
		req.Header.Set("X-CC-Signature", pairing.Sign(sg.key, method, path, ts, nonce, b))
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, out
}

func TestSignedAPIPairsAndSigns(t *testing.T) {
	_, srv, store := signedServer(t)
	var none *signer
	// Only the Tailscale owner gets anywhere, pages included.
	for _, login := range []string{"", "someone@example.com"} {
		if code, _ := none.do(t, srv, "GET", "/", login, nil); code != http.StatusForbidden {
			t.Fatalf("login %q: %d", login, code)
		}
	}
	if code, b := none.do(t, srv, "GET", "/", owner, nil); code != 200 || !strings.Contains(string(b), "gh-runner-manager") ||
		strings.Contains(string(b), "Proxmox") {
		t.Fatalf("owner page names the PC's manager: %d %s", code, b)
	}
	if code, b := none.do(t, srv, "GET", "/api/v1/status", owner, nil); code != 401 || !strings.Contains(string(b), `"unsigned"`) {
		t.Fatalf("unsigned: %d %s", code, b)
	}
	c, err := store.NewCode()
	if err != nil {
		t.Fatal(err)
	}
	secret := strings.Repeat("ab", 32)
	code, b := none.do(t, srv, "POST", "/api/v1/pair", owner, map[string]string{"deviceName": "Pixel 9", "secret": secret, "code": c})
	if code != 200 || !strings.Contains(string(b), `"device":"Pixel 9"`) || !strings.Contains(string(b), `"kind":"gh-runner-manager"`) {
		t.Fatalf("pair: %d %s", code, b)
	}
	key, _ := hex.DecodeString(secret)
	sg := &signer{name: "Pixel 9", key: key}
	code, b = sg.do(t, srv, "GET", "/api/v1/settings", owner, nil)
	if code != 200 {
		t.Fatalf("settings: %d %s", code, b)
	}
	// A PC shows its own settings and none of Proxmox's.
	if !strings.Contains(string(b), `"machine.availability"`) || strings.Contains(string(b), `"proxmox.node"`) ||
		strings.Contains(string(b), `"pool.default.template"`) {
		t.Fatalf("settings view: %s", b)
	}
	if code, b := sg.do(t, srv, "GET", "/api/v1/info", owner, nil); code != 200 || !strings.Contains(string(b), `"version":"test"`) {
		t.Fatalf("info: %d %s", code, b)
	}
	wrong := &signer{name: "Pixel 9", key: make([]byte, 32)}
	if code, b := wrong.do(t, srv, "GET", "/api/v1/settings", owner, nil); code != 401 || !strings.Contains(string(b), "bad_signature") {
		t.Fatalf("wrong key: %d %s", code, b)
	}
}

func TestSignedSaveKeepsProxmoxSettings(t *testing.T) {
	s, srv, store := signedServer(t)
	c, _ := store.NewCode()
	secret := strings.Repeat("cd", 32)
	var none *signer
	if code, b := none.do(t, srv, "POST", "/api/v1/pair", owner, map[string]string{"deviceName": "p", "secret": secret, "code": c}); code != 200 {
		t.Fatalf("pair: %d %s", code, b)
	}
	key, _ := hex.DecodeString(secret)
	sg := &signer{name: "p", key: key}
	values := map[string]string{}
	for k := range currentValues(s.Cfg) {
		values[k] = currentValues(s.Cfg).Get(k)
	}
	values["machine.availability"] = "idle"
	if code, b := sg.do(t, srv, "PUT", "/api/v1/settings", owner, map[string]any{"values": values}); code != 200 {
		t.Fatalf("save: %d %s", code, b)
	}
	if s.Cfg.Machine.Availability != "idle" || !s.Cfg.Docker() || s.Cfg.Web.Listen != config.DockerListen {
		t.Fatalf("saved: %+v", s.Cfg.Machine)
	}
}
