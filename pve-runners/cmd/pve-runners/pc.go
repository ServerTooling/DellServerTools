package main

// The same binary, installed as gh-runner-manager, is the GitHub runner manager on a Linux PC: it runs
// as the runner user (no root), keeps runners in that user's rootless Docker daemon, and serves the app
// over tailscale serve with paired, signed requests. Everything else (scale sets, reuse, warm spares,
// cache, images, logs, self-update) is the pve-runners code, through the backend interface.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"text/tabwriter"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/availability"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/buildinfo"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/dockerhost"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/github"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/images"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pairing"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/provision"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/reconcile"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/setup"
)

// managerName is the binary and user service name of the GitHub runner manager.
const managerName = "gh-runner-manager"

// pc is set when this binary runs as the GitHub runner manager.
var pc bool

// defaultConfig is --config's default; configDir holds the config and its secrets on a PC.
var (
	defaultConfig = config.DefaultPath
	configDir     = config.DefaultDir
)

// initPC switches the paths to the runner user's own folders (XDG layout).
func initPC() {
	pc = true
	home, _ := os.UserHomeDir()
	cfgHome := os.Getenv("XDG_CONFIG_HOME")
	if cfgHome == "" {
		cfgHome = filepath.Join(home, ".config")
	}
	dataHome := os.Getenv("XDG_DATA_HOME")
	if dataHome == "" {
		dataHome = filepath.Join(home, ".local", "share")
	}
	configDir = filepath.Join(cfgHome, managerName)
	defaultConfig = filepath.Join(configDir, "config.yaml")
	stateDir = filepath.Join(dataHome, managerName)
	binPath = filepath.Join(home, ".local", "bin", managerName)
	config.SetDir(configDir)
}

const pcUsage = `gh-runner-manager: ephemeral GitHub Actions runners in rootless Docker on this Linux PC

Usage:
  gh-runner-manager run                       the service (a user service of the runner user): autoscaling,
                                              cleanup, images, self-update, and the API the app uses
  gh-runner-manager pair                      print a one-time code to pair the Dell Server Tools app
  gh-runner-manager devices list|revoke NAME  paired app devices
  gh-runner-manager probe                     check runners can't reach the LAN or the tailnet
  gh-runner-manager spawn --pool NAME --owner ORG [--repo NAME]
                                              create one ephemeral runner now
  gh-runner-manager reconcile                 remove finished or expired runners once
  gh-runner-manager status                    show runners on this PC
  gh-runner-manager images list|pull|prune    runner images: show them, fetch pools' images now, age out old ones
  gh-runner-manager logs ship                 send new log lines to Loki now
  gh-runner-manager cache list|clear          shared runner caches
  gh-runner-manager config init|validate|show
  gh-runner-manager update [--now]            check for (and install) a newer release
  gh-runner-manager version

Flags common to all commands:
  --config PATH   (default ~/.config/gh-runner-manager/config.yaml)
`

// dockerHost is the runner user's daemon as a runner host.
func dockerHost(cfg *config.Config) *dockerhost.Host {
	return &dockerhost.Host{R: pve.ExecRunner{}, Docker: cfg.Machine.DockerHost, IDRange: cfg.Machine.IDRange,
		StateDir: filepath.Join(stateDir, "runners")}
}

// runnerHost is the host whose runners cleanup, the cache, status and log shipping look at.
func runnerHost(cfg *config.Config) guest.Host {
	if pc {
		return dockerHost(cfg)
	}
	return host(cfg)
}

// resolved sizes the PC's automatic values (max runners, pool cores and memory) from its cores and
// memory; Proxmox configs come back as they are.
func resolved(cfg *config.Config) *config.Config {
	if !pc {
		return cfg
	}
	return cfg.Resolve(runtime.NumCPU(), memTotalMB())
}

func memTotalMB() int {
	b, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 8192
	}
	for _, line := range strings.Split(string(b), "\n") {
		if f := strings.Fields(line); len(f) >= 2 && f[0] == "MemTotal:" {
			kb, _ := strconv.Atoi(f[1])
			return kb >> 10
		}
	}
	return 8192
}

func dockerImageManager(cfg *config.Config) *images.DockerManager {
	m := &images.Manager{Repo: cfg.Images.Repo, APIBase: github.DefaultAPI, HTTP: &http.Client{Timeout: 30 * time.Minute},
		PublicKey: buildinfo.UpdatePublicKey, GOARCH: runtime.GOARCH, CacheDir: filepath.Join(stateDir, "images"),
		DockerImages: cfg.Images.DockerImages, Nameservers: cfg.Network.DNS,
		Retention: time.Duration(cfg.Images.RetentionDays) * 24 * time.Hour, Now: time.Now}
	return &images.DockerManager{Manager: m, D: dockerHost(cfg)}
}

func pcProvisioner(cfg *config.Config) *provision.Provisioner {
	cfg = resolved(cfg)
	d := dockerHost(cfg)
	gate := &availability.Gate{M: cfg.Machine, Host: dockerhost.WithStats{Host: d}}
	p := &provision.Provisioner{Cfg: cfg, Host: d, GitHub: githubFor(cfg), Now: time.Now, TmpDir: os.TempDir(),
		Gate: gate.Check}
	if len(imageRefs(cfg)) > 0 {
		m := dockerImageManager(cfg)
		p.Templates = func(ctx context.Context, image string) (string, error) { return m.Ensure(ctx, images.ParseRef(image)) }
	}
	return p
}

func pcSyncImages(ctx context.Context, w io.Writer, cfg *config.Config, pull, prune bool) error {
	m := dockerImageManager(cfg)
	var errs []error
	refs := imageRefs(cfg)
	for _, r := range refs {
		if !pull {
			break
		}
		tag, err := m.Ensure(ctx, r)
		if err != nil {
			errs = append(errs, fmt.Errorf("image %s: %w", r, err))
			continue
		}
		slog.Info("image ready", "image", r.String(), "docker", tag)
		fmt.Fprintf(w, "image %s ready as %s\n", r, tag)
	}
	if !prune {
		return errors.Join(errs...)
	}
	runners, err := dockerHost(cfg).Runners(ctx)
	if err != nil {
		return errors.Join(append(errs, err)...)
	}
	removed, err := m.Prune(ctx, refs, images.DockerInUse(runners))
	for _, r := range removed {
		slog.Info("image pruned", "what", r.What, "reason", r.Reason)
		fmt.Fprintf(w, "pruned %s (%s)\n", r.What, r.Reason)
	}
	return errors.Join(append(errs, err)...)
}

func pcImages(ctx context.Context, out io.Writer, cfg *config.Config, sub string) error {
	switch sub {
	case "list":
		d := dockerHost(cfg)
		b, err := d.Output(ctx, dockerImageManager(cfg).ImagesCmd())
		if err != nil {
			return err
		}
		w := tabwriter.NewWriter(out, 0, 4, 2, ' ', 0)
		fmt.Fprintln(w, "IMAGE\tCREATED")
		for _, line := range strings.Split(strings.TrimSpace(string(b)), "\n") {
			var i struct{ Repository, Tag, CreatedAt string }
			if json.Unmarshal([]byte(line), &i) == nil && i.Repository != "" {
				fmt.Fprintf(w, "%s:%s\t%s\n", i.Repository, i.Tag, i.CreatedAt)
			}
		}
		return w.Flush()
	case "pull", "prune":
		return pcSyncImages(ctx, out, cfg, sub == "pull", sub == "prune")
	}
	return fmt.Errorf("unknown images command %q; use list, pull or prune", sub)
}

// tailscaleOwner is the login of this machine's Tailscale owner, from `tailscale status --json`.
func tailscaleOwner(ctx context.Context) (string, error) {
	out, err := exec.CommandContext(ctx, "tailscale", "status", "--json").Output()
	if err != nil {
		return "", fmt.Errorf("tailscale status: %w", err)
	}
	var st struct {
		Self struct{ UserID int64 }
		User map[string]struct{ LoginName string }
	}
	if err := json.Unmarshal(out, &st); err != nil {
		return "", err
	}
	u, ok := st.User[strconv.FormatInt(st.Self.UserID, 10)]
	if !ok || u.LoginName == "" {
		return "", errors.New("tailscale status names no owner for this machine")
	}
	return u.LoginName, nil
}

func pairingStore() *pairing.Store { return &pairing.Store{Dir: filepath.Join(configDir, "devices")} }

// startPCWeb serves the app's API on loopback (plain HTTP: tailscale serve encrypts it on the tailnet).
func startPCWeb(ctx context.Context, cfg *config.Config, cfgPath string, imageBusy *atomic.Bool) (stop func()) {
	if !cfg.Web.On() {
		return func() {}
	}
	s, err := setup.NewServer(cfg, cfgPath)
	if err != nil {
		slog.Error("app API off", "err", err)
		return func() {}
	}
	s.Service = &setup.Service{Signed: pairingStore(), Owner: tailscaleOwner,
		SecretDir: configDir, FailDelay: time.Second, Saved: restartSoon, Ctx: ctx,
		Status:  func(ctx context.Context) (*setup.StatusReport, error) { return statusReport(ctx, cfgPath) },
		Actions: webActions(cfgPath, imageBusy),
		Info:    func() map[string]any { return map[string]any{"version": buildinfo.Version} }}
	srv := &http.Server{Addr: cfg.Web.Listen, Handler: s.Handler(), ReadHeaderTimeout: 10 * time.Second}
	go func() {
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			slog.Error("app API", "err", err)
		}
	}()
	slog.Info("app API on loopback; tailscale serve shares it", "listen", cfg.Web.Listen)
	done, closed := make(chan struct{}), make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
		case <-done:
		}
		_ = srv.Close()
		close(closed)
	}()
	return func() { close(done); <-closed }
}

func pcStatusReport(ctx context.Context, cfg *config.Config) (*setup.StatusReport, error) {
	cfg = resolved(cfg)
	d := dockerHost(cfg)
	// With usage, so the app's runner cards show CPU and memory as they do for Proxmox containers.
	runners, err := dockerhost.WithStats{Host: d}.Runners(ctx)
	if err != nil {
		return nil, err
	}
	sort.Slice(runners, func(i, j int) bool { return runners[i].VMID < runners[j].VMID })
	r := &setup.StatusReport{Version: buildinfo.Version, Host: cfg.HostID, Max: cfg.MaxRunners(), Storage: "rootless Docker"}
	for _, g := range runners {
		r.Runners = append(r.Runners, statusRow(g))
	}
	for _, a := range reconcile.Plan(cfg, runners, time.Now()) {
		r.Pending = append(r.Pending, fmt.Sprintf("%d (%s)", a.VMID, a.Reason))
	}
	if err := d.Isolate(ctx, cfg.Network); err != nil {
		r.Warnings = append(r.Warnings, err.Error()+"; spawning is refused")
	}
	gate := &availability.Gate{M: cfg.Machine, Host: dockerhost.WithStats{Host: d}}
	if err := gate.Check(ctx); err != nil {
		r.Warnings = append(r.Warnings, "not taking new jobs now: "+strings.TrimPrefix(err.Error(), provision.ErrAtCapacity.Error()+": "))
	}
	return r, nil
}

func statusRow(g pve.Guest) setup.RunnerRow {
	age := "?"
	var sec int64
	if _, err := fmt.Sscan(g.TagValue("created"), &sec); err == nil && sec > 0 {
		age = time.Since(time.Unix(sec, 0)).Round(time.Second).String()
	}
	return setup.RunnerRow{ID: g.VMID, Name: g.Name, Status: g.Status, Pool: g.TagValue("pool"), Owner: g.TagValue("owner"),
		Age: age, Tags: g.Tags(), Cores: g.CPU * g.MaxCPU, Mem: g.Mem, MaxMem: g.MaxMem}
}

// pcConfigInit writes the PC's first config, pointing at this user's rootless Docker socket.
func pcConfigInit(path string) (bool, error) {
	if data, err := os.ReadFile(path); err == nil && strings.TrimSpace(string(data)) != "" {
		return false, nil
	}
	c := config.InitialPC(nodeName())
	c.Machine.DockerHost = fmt.Sprintf("unix:///run/user/%d/docker.sock", os.Getuid())
	c.Cache.Dir = filepath.Join(stateDir, "cache")
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return false, err
	}
	return true, c.Save(path)
}

func cmdPair(w io.Writer) error {
	code, err := pairingStore().NewCode()
	if err != nil {
		return err
	}
	fmt.Fprintf(w, "Pairing code: %s\n", code)
	fmt.Fprintf(w, "In the Dell Server Tools app: Devices > Add > GitHub runner manager. It works once, for %d minutes.\n",
		int(pairing.CodeTTL.Minutes()))
	return nil
}

func cmdDevices(w io.Writer, args []string) error {
	st := pairingStore()
	if len(args) == 0 || args[0] == "list" {
		names, err := st.Names()
		if err != nil {
			return err
		}
		if len(names) == 0 {
			fmt.Fprintln(w, "no paired devices; run gh-runner-manager pair")
		}
		for _, n := range names {
			fmt.Fprintln(w, n)
		}
		return nil
	}
	if args[0] == "revoke" && len(args) == 2 {
		ok, err := st.Revoke(args[1])
		if err == nil && !ok {
			return fmt.Errorf("no paired device %q", args[1])
		}
		if err == nil {
			fmt.Fprintf(w, "revoked %s\n", args[1])
		}
		return err
	}
	return errors.New("usage: gh-runner-manager devices list|revoke NAME")
}

func cmdProbe(ctx context.Context, w io.Writer, cfgPath string) error {
	cfg, err := config.Load(cfgPath)
	if err != nil {
		return err
	}
	if err := dockerhost.DialProbe(cfg.Network.Blocked)(ctx); err != nil {
		return err
	}
	fmt.Fprintf(w, "ok: the runner user can't reach %s\n", strings.Join(cfg.Network.Blocked, ", "))
	return nil
}
