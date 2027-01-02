// Package dockerhost is the runner host of the GitHub runner manager on a Linux PC: every runner is a
// container of the runner user's own rootless Docker daemon, booting the same ubuntu-latest image the
// Proxmox containers use. Nothing here needs root; the one-time setup (setup.sh) made the user, its
// daemon and the firewall rule that keeps everything it runs off the LAN.
//
// Docker labels can't change after a container is made, so the tags runner state lives in (pool, owner,
// reuse, ...) are kept in one small file per runner under StateDir, next to an immutable label that
// marks the container as ours. Every destructive call checks that label, the name and the ID range.
package dockerhost

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// Label marks containers this tool made; IDLabel holds the runner ID their name also carries.
const (
	Label   = "gh-runner"
	IDLabel = "gh-runner.id"
	// Prefix starts every runner container's name; the ID follows.
	Prefix = "gh-runner-"
	// CacheMount is where a pool's shared cache appears in a runner, as in the Proxmox containers.
	CacheMount = "/opt/pve-cache"
)

// ErrNotOwned refuses an action on a container this tool didn't make.
var ErrNotOwned = pve.ErrNotOwned

type Host struct {
	R pve.Runner
	// Docker is the runner user's daemon socket (unix://...); empty uses the docker CLI's default.
	Docker  string
	IDRange [2]int
	// StateDir holds each runner's tags file.
	StateDir string
	// Probe checks the egress rule before runners start (see isolate.go); nil uses DialProbe.
	Probe func(ctx context.Context) error
}

// Name is runner id's container name.
func Name(id int) string { return Prefix + strconv.Itoa(id) }

// VolumeName is runner id's volume for /var/lib/docker: Docker in the job needs a real filesystem
// under it (overlay on overlay doesn't work), and a new named volume starts as a copy of the image's
// folder, so the Docker images preloaded in the template come along.
func VolumeName(id int) string { return Name(id) + "-docker" }

// ContainerdVolumeName is runner id's volume for /var/lib/containerd. Docker's containerd image store
// (the default since Docker 29) keeps image layers and build mounts there, not under /var/lib/docker,
// and an overlay mount on the container's own overlay root fails with "invalid argument": every
// pull, `docker run` and `docker build` in a job did. Like VolumeName it starts as a copy of the
// image's folder, so images baked into the template stay.
func ContainerdVolumeName(id int) string { return Name(id) + "-containerd" }

// VolumeArgs mounts a runner's (or the preload container's) Docker folders from the two volumes.
func VolumeArgs(docker, containerd string) []string {
	return []string{"--volume", docker + ":/var/lib/docker", "--volume", containerd + ":/var/lib/containerd"}
}

// SeedVolume holds the Docker images preloaded for a runner image (images.docker_images); a runner's
// own volume starts as a copy of it, so jobs find them on disk.
func SeedVolume(image string) string {
	var b strings.Builder
	for _, r := range strings.TrimPrefix(image, "gh-runner-image:") {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '.' || r == '_' || r == '-' {
			b.WriteRune(r)
		} else {
			b.WriteByte('-')
		}
	}
	return "gh-runner-seed-" + b.String()
}

// SeedCopyCmd copies a seed volume into a new runner's volume, using the runner image's own cp with no
// network.
func (h *Host) SeedCopyCmd(id int, image string) pve.Cmd {
	seed := SeedVolume(image)
	return h.DockerCmd("run", "--rm", "--network", "none",
		"--volume", seed+":/from:ro", "--volume", VolumeName(id)+":/to",
		"--volume", seed+"-containerd:/fromc:ro", "--volume", ContainerdVolumeName(id)+":/toc",
		"--entrypoint", "sh", image, "-c", "cp -a /from/. /to/ && cp -a /fromc/. /toc/")
}

// DockerCmd builds a docker CLI call on h's daemon.
func (h *Host) DockerCmd(args ...string) pve.Cmd {
	if h.Docker != "" {
		args = append([]string{"--host", h.Docker}, args...)
	}
	return pve.Cmd{Name: "docker", Args: args}
}

// run runs c; pve.ExecRunner's error already names the command and carries its stderr.
func (h *Host) run(ctx context.Context, c pve.Cmd) ([]byte, error) {
	return h.R.Run(ctx, c.Name, c.Args...)
}

func (h *Host) Output(ctx context.Context, c pve.Cmd) ([]byte, error) { return h.run(ctx, c) }

func (h *Host) Exec(ctx context.Context, c pve.Cmd) error {
	_, err := h.run(ctx, c)
	return err
}

func (h *Host) inRange(id int) bool { return id >= h.IDRange[0] && id <= h.IDRange[1] }

// psEntry is one line of `docker ps --format '{{json .}}'`.
type psEntry struct {
	ID        string `json:"ID"`
	Names     string `json:"Names"`
	State     string `json:"State"`
	Labels    string `json:"Labels"`
	CreatedAt string `json:"CreatedAt"`
}

// createdAtLayout is how `docker ps` prints CreatedAt, e.g. "2026-12-23 11:19:14 -0600 CST".
const createdAtLayout = "2006-01-02 15:04:05 -0700 MST"

func (e psEntry) label(key string) (string, bool) {
	for _, kv := range strings.Split(e.Labels, ",") {
		if k, v, ok := strings.Cut(kv, "="); ok && k == key {
			return v, true
		}
	}
	return "", false
}

// PsCmd lists every container of the daemon, ours or not, one JSON object per line.
func (h *Host) PsCmd() pve.Cmd {
	return h.DockerCmd("ps", "-a", "--no-trunc", "--format", "{{json .}}")
}

func (h *Host) containers(ctx context.Context) ([]psEntry, error) {
	out, err := h.run(ctx, h.PsCmd())
	if err != nil {
		return nil, err
	}
	var es []psEntry
	sc := bufio.NewScanner(bytes.NewReader(out))
	sc.Buffer(make([]byte, 0, 64<<10), 1<<20)
	for sc.Scan() {
		line := bytes.TrimSpace(sc.Bytes())
		if len(line) == 0 {
			continue
		}
		var e psEntry
		if err := json.Unmarshal(line, &e); err != nil {
			return nil, fmt.Errorf("docker ps: %w", err)
		}
		es = append(es, e)
	}
	return es, sc.Err()
}

// owned reports the runner ID of a container this tool made: our label, the name that goes with its ID
// label, and an ID inside the configured range.
func (h *Host) owned(e psEntry) (int, bool) {
	if v, ok := e.label(Label); !ok || v != "1" {
		return 0, false
	}
	v, _ := e.label(IDLabel)
	id, err := strconv.Atoi(v)
	if err != nil || !h.inRange(id) || strings.TrimPrefix(e.Names, "/") != Name(id) {
		return 0, false
	}
	return id, true
}

// Runners lists the runner containers this tool owns, with their tags.
func (h *Host) Runners(ctx context.Context) ([]guest.Guest, error) {
	es, err := h.containers(ctx)
	if err != nil {
		return nil, err
	}
	var out []guest.Guest
	for _, e := range es {
		id, ok := h.owned(e)
		if !ok {
			continue
		}
		status := "stopped"
		if e.State == "running" {
			status = "running"
		}
		tags := ""
		st, err := h.readState(id)
		if err != nil {
			// Its tags are lost, so nothing would ever pick it (it was skipped silently and stayed
			// stopped for good). Configure writes the state before it makes the container, so a
			// container without one is never a spawn in progress: mark it, with Docker's creation
			// time, for reconcile to remove once it has stopped.
			tags = pve.Tag + ";" + pve.NoStateTag
			if t, perr := time.Parse(createdAtLayout, e.CreatedAt); perr == nil {
				tags += ";created-" + strconv.FormatInt(t.Unix(), 10)
			}
		} else {
			tags = strings.Join(st.Tags, ";")
		}
		out = append(out, guest.Guest{VMID: id, Name: st.Name, Type: "docker", Status: status, RawTags: tags})
	}
	slices.SortFunc(out, func(a, b guest.Guest) int { return a.VMID - b.VMID })
	return out, nil
}

// NextFreeID picks the lowest ID in the range that no container's name uses, ours or not, and that has
// no state file. Destroy removes the state file last, after the container and its volumes, so an ID
// stays taken until its destroy has finished: a new runner under an ID whose old volumes were still
// being removed had its fresh state file deleted by the end of that destroy, and was never cleaned up.
func (h *Host) NextFreeID(ctx context.Context) (int, error) {
	es, err := h.containers(ctx)
	if err != nil {
		return 0, err
	}
	used := map[string]bool{}
	for _, e := range es {
		used[strings.TrimPrefix(e.Names, "/")] = true
	}
	for id := h.IDRange[0]; id <= h.IDRange[1]; id++ {
		if used[Name(id)] {
			continue
		}
		if _, err := os.Stat(h.statePath(id)); err == nil || !errors.Is(err, os.ErrNotExist) {
			continue
		}
		return id, nil
	}
	return 0, fmt.Errorf("no free runner ID left in %d-%d", h.IDRange[0], h.IDRange[1])
}

// Destroy removes an owned runner container with its Docker volume and state. It lists the containers
// again first, so a stale list can never remove something else of that name.
func (h *Host) Destroy(ctx context.Context, id int) error {
	es, err := h.containers(ctx)
	if err != nil {
		return err
	}
	for _, e := range es {
		if strings.TrimPrefix(e.Names, "/") != Name(id) {
			continue
		}
		if got, ok := h.owned(e); !ok || got != id {
			return fmt.Errorf("%w: %s", ErrNotOwned, e.Names)
		}
		if err := h.Exec(ctx, h.DockerCmd("rm", "-f", "-v", Name(id))); err != nil {
			return err
		}
	}
	if !h.inRange(id) {
		return fmt.Errorf("%w: %d is outside %d-%d", ErrNotOwned, id, h.IDRange[0], h.IDRange[1])
	}
	// The volume is named, so rm -v leaves it; a spawn that failed before the container existed may
	// have left one too. Neither can belong to anything else: the name carries our prefix and ID.
	if err := h.Exec(ctx, h.DockerCmd("volume", "rm", "-f", VolumeName(id), ContainerdVolumeName(id))); err != nil {
		return err
	}
	if err := os.Remove(h.statePath(id)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

// DestroyGuest destroys g only while its ID still holds the same runner (same created tag); a runner
// made since under that ID is left alone, and one already gone is no error.
func (h *Host) DestroyGuest(ctx context.Context, g pve.Guest) error {
	mu, _ := destroyLocks.LoadOrStore(g.VMID, &sync.Mutex{})
	mu.(*sync.Mutex).Lock()
	defer mu.(*sync.Mutex).Unlock()
	if g.HasTag(pve.NoStateTag) {
		// It had no state when listed; one there now belongs to something newer, so leave it.
		if _, err := os.Stat(h.statePath(g.VMID)); err == nil {
			return nil
		}
		return h.Destroy(ctx, g.VMID)
	}
	if want := g.TagValue("created"); want != "" {
		st, err := h.readState(g.VMID)
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		if err != nil {
			return err
		}
		if (pve.Guest{RawTags: strings.Join(st.Tags, ";")}).TagValue("created") != want {
			return nil
		}
	}
	return h.Destroy(ctx, g.VMID)
}

// destroyLocks serializes DestroyGuest per ID: reconcile and the autoscaler can pick the same runner.
var destroyLocks sync.Map // int -> *sync.Mutex

// state is one runner's mutable record: its runner name, tags and notes (what the job is).
type state struct {
	Name  string   `json:"name"`
	Tags  []string `json:"tags"`
	Notes string   `json:"notes,omitempty"`
}

func (h *Host) statePath(id int) string { return filepath.Join(h.StateDir, strconv.Itoa(id)+".json") }

func (h *Host) readState(id int) (state, error) {
	var st state
	b, err := os.ReadFile(h.statePath(id))
	if err != nil {
		return st, err
	}
	return st, json.Unmarshal(b, &st)
}

// writeState replaces the file in one rename, so a reader never sees half of it.
func (h *Host) writeState(id int, st state) error {
	if err := os.MkdirAll(h.StateDir, 0o700); err != nil {
		return err
	}
	b, err := json.Marshal(st)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(h.StateDir, ".state-*")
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
	return os.Rename(tmp.Name(), h.statePath(id))
}

func (h *Host) ownedNow(ctx context.Context, id int) error {
	gs, err := h.Runners(ctx)
	if err != nil {
		return err
	}
	if !slices.ContainsFunc(gs, func(g guest.Guest) bool { return g.VMID == id }) {
		return fmt.Errorf("%w: %s", ErrNotOwned, Name(id))
	}
	return nil
}

func (h *Host) SetTags(ctx context.Context, id int, tags []string) error {
	if err := h.ownedNow(ctx, id); err != nil {
		return err
	}
	st, _ := h.readState(id)
	st.Tags = tags
	return h.writeState(id, st)
}

func (h *Host) SetLabel(ctx context.Context, id int, tags []string, notes string) error {
	if err := h.ownedNow(ctx, id); err != nil {
		return err
	}
	st, _ := h.readState(id)
	st.Tags, st.Notes = tags, notes
	return h.writeState(id, st)
}

// ExecCmd runs argv in runner id.
func (h *Host) ExecCmd(id int, argv ...string) pve.Cmd {
	return h.DockerCmd(append([]string{"exec", Name(id)}, argv...)...)
}

func (h *Host) GuestExec(ctx context.Context, id int, argv ...string) error {
	return h.Exec(ctx, h.ExecCmd(id, argv...))
}

func (h *Host) GuestOutput(ctx context.Context, id int, argv ...string) ([]byte, error) {
	return h.run(ctx, h.ExecCmd(id, argv...))
}

// Push copies a host file into runner id and sets its mode, as pct push --perms does.
func (h *Host) Push(ctx context.Context, id int, src, dst, perms string) error {
	if err := h.Exec(ctx, h.DockerCmd("cp", src, Name(id)+":"+dst)); err != nil {
		return err
	}
	return h.GuestExec(ctx, id, "chmod", perms, dst)
}

func (h *Host) RunnerUnitState(ctx context.Context, id int) (string, error) {
	out, err := h.GuestOutput(ctx, id, "systemctl", "is-active", "gh-runner.service")
	if state := strings.TrimSpace(firstLine(out)); validUnitState(state) {
		return state, nil
	}
	return "", err
}

// validUnitState tells systemctl's answer from docker's own error text, since is-active exits non-zero
// for every state but active.
func validUnitState(s string) bool {
	return slices.Contains([]string{"active", "inactive", "failed", "activating", "deactivating", "reloading"}, s)
}

func firstLine(b []byte) string {
	s, _, _ := strings.Cut(string(b), "\n")
	return s
}

func (h *Host) RunnerPhase(ctx context.Context, id int) (string, error) {
	out, err := h.GuestOutput(ctx, id, "sh", "-c", pve.PhaseScript)
	if err != nil {
		return pve.PhaseStarting, err
	}
	return pve.ParsePhase(out), nil
}

// FreeMemoryMB is the PC's MemAvailable.
func (h *Host) FreeMemoryMB(ctx context.Context) (int, error) {
	out, err := h.run(ctx, pve.MemInfoCmd())
	if err != nil {
		return 0, err
	}
	kb, ok := memField(out, "MemAvailable:")
	if !ok {
		return 0, errors.New("/proc/meminfo has no MemAvailable")
	}
	return int(kb >> 10), nil
}

func memField(b []byte, key string) (int64, bool) {
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) >= 2 && f[0] == key {
			n, err := strconv.ParseInt(f[1], 10, 64)
			return n, err == nil
		}
	}
	return 0, false
}

// Prepare has nothing to do: there are no resource pools.
func (h *Host) Prepare(context.Context, string) error { return nil }

// Create only checks the image is there; the container is made by Configure, since Docker sets size,
// mounts and labels at creation.
func (h *Host) Create(ctx context.Context, id int, s guest.Spec) error {
	if err := h.Exec(ctx, h.DockerCmd("image", "inspect", "--format", "{{.Id}}", s.Template)); err != nil {
		return fmt.Errorf("runner image %s is not on this PC: %w", s.Template, err)
	}
	return nil
}

var dnsRe = regexp.MustCompile(`^[0-9a-fA-F:.]+$`)

// CreateCmd makes runner id's container. systemd boots in it as in a Proxmox container: privileged is
// confined to the runner user's namespace (rootless Docker), and Docker in the job needs it.
func (h *Host) CreateCmd(id int, s guest.Spec) pve.Cmd {
	args := []string{"create", "--name", Name(id), "--hostname", s.Name,
		"--label", Label + "=1", "--label", IDLabel + "=" + strconv.Itoa(id),
		"--privileged", "--cgroupns", "private", "--tmpfs", "/run", "--tmpfs", "/run/lock",
		"--stop-signal", "SIGRTMIN+3", "--env", "container=docker"}
	args = append(args, VolumeArgs(VolumeName(id), ContainerdVolumeName(id))...)
	if s.Cores > 0 {
		args = append(args, "--cpus", strconv.Itoa(s.Cores))
	}
	if s.MemoryMB > 0 {
		// The same as memory: no swap on top, like a Proxmox container with swap 0.
		m := strconv.Itoa(s.MemoryMB) + "m"
		args = append(args, "--memory", m, "--memory-swap", m)
	}
	if s.CacheDir != "" {
		args = append(args, "--volume", s.CacheDir+":"+CacheMount)
	}
	for _, ns := range s.Nameservers {
		if dnsRe.MatchString(ns) {
			args = append(args, "--dns", ns)
		}
	}
	// Docker sets up eth0 itself, so networkd never reports it online and wait-online held boot (and
	// the runner, which starts once boot is done) for its full 2-minute timeout. systemd in a container
	// reads kernel command line options from its arguments.
	args = append(args, s.Template, "/sbin/init", "systemd.mask=systemd-networkd-wait-online.service")
	return h.DockerCmd(args...)
}

// Configure makes the container, then records its tags; from here it counts as one of the runners.
func (h *Host) Configure(ctx context.Context, id int, s guest.Spec) error {
	if !h.inRange(id) {
		return fmt.Errorf("%w: %d is outside %d-%d", ErrNotOwned, id, h.IDRange[0], h.IDRange[1])
	}
	// Tags first: a container listed before its tags are written would look untagged to a reader.
	if err := h.writeState(id, state{Name: s.Name, Tags: s.Tags, Notes: s.Description}); err != nil {
		return err
	}
	// A filled volume isn't seeded from the image by Docker, so the seed carries the image's own
	// preloaded images too (it was made from the image the same way).
	if h.Exec(ctx, h.DockerCmd("volume", "inspect", SeedVolume(s.Template), SeedVolume(s.Template)+"-containerd")) == nil {
		if err := h.Exec(ctx, h.SeedCopyCmd(id, s.Template)); err != nil {
			return fmt.Errorf("copy preloaded Docker images: %w", err)
		}
	}
	return h.Exec(ctx, h.CreateCmd(id, s))
}

func (h *Host) Boot(ctx context.Context, id int, _ guest.Spec) error {
	return h.Exec(ctx, h.DockerCmd("start", Name(id)))
}

// Isolate checks, from this process, that the runner user can't reach the LAN or the tailnet. The rule
// is the runner user's (nftables meta skuid), and the daemon, its network helper and this process all
// run as that user, so a refused connection here means the runners' traffic is refused too.
func (h *Host) Isolate(ctx context.Context, n config.Network) error {
	probe := h.Probe
	if probe == nil {
		probe = DialProbe(n.Blocked)
	}
	return probe(ctx)
}
