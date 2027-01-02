package dockerhost

import (
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"

	"context"
	"errors"
	"net"
	"os"
	"slices"
	"strings"
	"syscall"
	"testing"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/provision"
)

var _ provision.Backend = (*Host)(nil)

// fake answers docker commands from a table keyed by the argv after the --host flag, and records every call.
type fake struct {
	out   map[string]string
	fail  map[string]bool
	calls []string
}

func (f *fake) Run(_ context.Context, name string, args ...string) ([]byte, error) {
	call := name + " " + strings.Join(args, " ")
	f.calls = append(f.calls, call)
	key := strings.TrimPrefix(call, "docker --host unix:///run/user/1001/docker.sock ")
	if f.fail[key] {
		return []byte("boom"), errors.New("exit status 1")
	}
	return []byte(f.out[key]), nil
}

const ps = "ps -a --no-trunc --format {{json .}}"

// psLines: one of ours, one in range with a foreign name, one out of range, one unlabelled.
const psLines = `{"ID":"a","Names":"gh-runner-9000","State":"running","Labels":"gh-runner=1,gh-runner.id=9000"}
{"ID":"b","Names":"impostor","State":"running","Labels":"gh-runner=1,gh-runner.id=9001"}
{"ID":"c","Names":"gh-runner-8000","State":"exited","Labels":"gh-runner=1,gh-runner.id=8000"}
{"ID":"d","Names":"gh-runner-9002","State":"exited","Labels":"other=1"}
`

func newHost(t *testing.T) (*Host, *fake) {
	f := &fake{out: map[string]string{ps: psLines}, fail: map[string]bool{}}
	return &Host{R: f, Docker: "unix:///run/user/1001/docker.sock", IDRange: [2]int{9000, 9099}, StateDir: t.TempDir()}, f
}

func TestRunnersListsOnlyOwnedContainers(t *testing.T) {
	h, _ := newHost(t)
	if err := h.writeState(9000, state{Name: "gh-mypc-default-9000", Tags: []string{"gh-runner", "pool-default"}}); err != nil {
		t.Fatal(err)
	}
	gs, err := h.Runners(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(gs) != 1 || gs[0].VMID != 9000 || gs[0].Status != "running" || gs[0].Name != "gh-mypc-default-9000" ||
		gs[0].TagValue("pool") != "default" {
		t.Fatalf("runners: %+v", gs)
	}
}

func TestCreateCmdExactArgv(t *testing.T) {
	h, _ := newHost(t)
	got := h.CreateCmd(9003, guest.Spec{Template: "gh-runner-image:ubuntu-latest-20261201-7", Name: "gh-mypc-default-9003",
		Cores: 4, MemoryMB: 8192, CacheDir: "/home/runner-user/cache/example-org", Nameservers: []string{"192.0.2.53", "bad;arg"}})
	want := "docker --host unix:///run/user/1001/docker.sock create --name gh-runner-9003 --hostname gh-mypc-default-9003 " +
		"--label gh-runner=1 --label gh-runner.id=9003 --privileged --cgroupns private --tmpfs /run --tmpfs /run/lock " +
		"--stop-signal SIGRTMIN+3 --env container=docker --volume gh-runner-9003-docker:/var/lib/docker --volume gh-runner-9003-containerd:/var/lib/containerd --cpus 4 " +
		"--memory 8192m --memory-swap 8192m --volume /home/runner-user/cache/example-org:/opt/pve-cache --dns 192.0.2.53 " +
		"gh-runner-image:ubuntu-latest-20261201-7 /sbin/init systemd.mask=systemd-networkd-wait-online.service"
	if got.String() != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}

func TestConfigureTagsBeforeCreate(t *testing.T) {
	h, f := newHost(t)
	if err := h.Configure(context.Background(), 9003, guest.Spec{Template: "img", Name: "n", Tags: []string{"gh-runner", "pool-x"}}); err != nil {
		t.Fatal(err)
	}
	st, err := h.readState(9003)
	if err != nil || st.Name != "n" || !slices.Equal(st.Tags, []string{"gh-runner", "pool-x"}) {
		t.Fatalf("state %+v %v", st, err)
	}
	// No seed volume (the fake fails inspect only when told): here inspect succeeds, so it copies first.
	if !strings.Contains(f.calls[1], " run --rm --network none --volume gh-runner-seed-img:/from:ro --volume gh-runner-9003-docker:/to "+
		"--volume gh-runner-seed-img-containerd:/fromc:ro --volume gh-runner-9003-containerd:/toc --entrypoint sh img -c cp -a /from/. /to/ && cp -a /fromc/. /toc/") ||
		!strings.Contains(f.calls[2], " create --name gh-runner-9003 ") {
		t.Fatalf("calls %q", f.calls)
	}
	if err := h.Configure(context.Background(), 8000, guest.Spec{}); !errors.Is(err, ErrNotOwned) {
		t.Fatalf("out of range must be refused: %v", err)
	}
}

func TestConfigureWithoutSeed(t *testing.T) {
	h, f := newHost(t)
	f.fail["volume inspect gh-runner-seed-img gh-runner-seed-img-containerd"] = true
	if err := h.Configure(context.Background(), 9003, guest.Spec{Template: "img", Name: "n"}); err != nil {
		t.Fatal(err)
	}
	if len(f.calls) != 2 || !strings.Contains(f.calls[1], " create ") {
		t.Fatalf("calls %q", f.calls)
	}
	if SeedVolume("gh-runner-image:ubuntu-latest-20261201-7-docker-ab12") != "gh-runner-seed-ubuntu-latest-20261201-7-docker-ab12" {
		t.Fatal(SeedVolume("gh-runner-image:ubuntu-latest-20261201-7-docker-ab12"))
	}
}

func TestDestroy(t *testing.T) {
	h, f := newHost(t)
	_ = h.writeState(9000, state{Name: "x"})
	if err := h.Destroy(context.Background(), 9000); err != nil {
		t.Fatal(err)
	}
	d := "docker --host unix:///run/user/1001/docker.sock "
	want := []string{d + ps, d + "rm -f -v gh-runner-9000", d + "volume rm -f gh-runner-9000-docker gh-runner-9000-containerd"}
	if !slices.Equal(f.calls, want) {
		t.Fatalf("calls %q", f.calls)
	}
	if _, err := h.readState(9000); err == nil {
		t.Fatal("state must be removed")
	}
	// Gone already: only the leftover volume is removed.
	f.calls = nil
	if err := h.Destroy(context.Background(), 9050); err != nil || len(f.calls) != 2 {
		t.Fatalf("%v %q", err, f.calls)
	}
}

func TestDestroyGuestOnlyTheSameRunner(t *testing.T) {
	h, f := newHost(t)
	ctx := context.Background()
	old := pve.Guest{VMID: 9000, RawTags: "gh-runner;created-100"}
	// A new runner was made under the same ID since the list was read: it stays.
	_ = h.writeState(9000, state{Name: "x", Tags: []string{"gh-runner", "created-200"}})
	if err := h.DestroyGuest(ctx, old); err != nil || len(f.calls) != 0 {
		t.Fatalf("%v %q", err, f.calls)
	}
	// Still the same runner: destroyed.
	_ = h.writeState(9000, state{Name: "x", Tags: []string{"gh-runner", "created-100"}})
	if err := h.DestroyGuest(ctx, old); err != nil || !slices.Contains(f.calls,
		"docker --host unix:///run/user/1001/docker.sock rm -f -v gh-runner-9000") {
		t.Fatalf("%v %q", err, f.calls)
	}
	// Gone already: nothing to do.
	f.calls = nil
	if err := h.DestroyGuest(ctx, old); err != nil || len(f.calls) != 0 {
		t.Fatalf("%v %q", err, f.calls)
	}
}

func TestDestroyRefusesWhatIsNotOurs(t *testing.T) {
	h, f := newHost(t)
	f.out[ps] = `{"Names":"gh-runner-9000","State":"running","Labels":"other=1"}` + "\n"
	if err := h.Destroy(context.Background(), 9000); !errors.Is(err, ErrNotOwned) {
		t.Fatalf("unlabelled: %v", err)
	}
	if err := h.Destroy(context.Background(), 8000); !errors.Is(err, ErrNotOwned) {
		t.Fatalf("out of range: %v", err)
	}
	for _, c := range f.calls {
		if strings.Contains(c, " rm ") {
			t.Fatalf("nothing may be removed: %q", f.calls)
		}
	}
}

func TestTagsOnlyOnOwnedRunners(t *testing.T) {
	h, _ := newHost(t)
	ctx := context.Background()
	if err := h.SetTags(ctx, 9001, []string{"x"}); !errors.Is(err, ErrNotOwned) {
		t.Fatalf("impostor: %v", err)
	}
	if err := h.SetLabel(ctx, 9000, []string{"gh-runner", "kept-1"}, "job"); err != nil {
		t.Fatal(err)
	}
	st, _ := h.readState(9000)
	if st.Notes != "job" || st.Tags[1] != "kept-1" {
		t.Fatalf("%+v", st)
	}
}

func TestPushAndExec(t *testing.T) {
	h, f := newHost(t)
	if err := h.Push(context.Background(), 9000, "/tmp/s", "/etc/gh-runner/jitconfig", "0600"); err != nil {
		t.Fatal(err)
	}
	d := "docker --host unix:///run/user/1001/docker.sock "
	want := []string{d + "cp /tmp/s gh-runner-9000:/etc/gh-runner/jitconfig", d + "exec gh-runner-9000 chmod 0600 /etc/gh-runner/jitconfig"}
	if !slices.Equal(f.calls, want) {
		t.Fatalf("calls %q", f.calls)
	}
}

func TestUnitStateAndPhase(t *testing.T) {
	h, f := newHost(t)
	f.out["exec gh-runner-9000 systemctl is-active gh-runner.service"] = "inactive\n"
	if s, err := h.RunnerUnitState(context.Background(), 9000); s != "inactive" || err != nil {
		t.Fatalf("%q %v", s, err)
	}
	f.out["exec gh-runner-9000 sh -c "+phaseKey()] = "2026-12-08 Running job: build\n"
	if p, _ := h.RunnerPhase(context.Background(), 9000); p != "busy" {
		t.Fatalf("phase %q", p)
	}
}

func phaseKey() string {
	return "journalctl -u gh-runner.service -o cat --no-pager | " +
		"grep -e 'Listening for Jobs' -e 'Running job' -e 'completed with result' | tail -n 1"
}

func TestNextFreeIDSkipsEveryName(t *testing.T) {
	h, f := newHost(t)
	f.out[ps] = `{"Names":"gh-runner-9000"}` + "\n" + `{"Names":"gh-runner-9001"}` + "\n"
	if id, err := h.NextFreeID(context.Background()); id != 9002 || err != nil {
		t.Fatalf("%d %v", id, err)
	}
}

func TestFreeMemory(t *testing.T) {
	h, f := newHost(t)
	f.out["cat /proc/meminfo"] = "MemTotal: 49152000 kB\nMemAvailable:   20971520 kB\n"
	if mb, err := h.FreeMemoryMB(context.Background()); mb != 20480 || err != nil {
		t.Fatalf("%d %v", mb, err)
	}
}

func TestProbe(t *testing.T) {
	old := Send
	t.Cleanup(func() { Send = old })
	var dialed []string
	Send = func(_ context.Context, addr string) error {
		dialed = append(dialed, addr)
		return &net.OpError{Op: "write", Err: syscall.EPERM}
	}
	if err := DialProbe([]string{"10.0.0.0/8", "fc00::/7"})(context.Background()); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(dialed, []string{"10.0.0." + "1:9", "[fc00::1]:9"}) {
		t.Fatalf("dialed %q", dialed)
	}
	Send = func(context.Context, string) error { return nil }
	if err := DialProbe([]string{"192.168.0.0/16"})(context.Background()); err == nil {
		t.Fatal("a datagram that left means the rule is missing")
	}
	h, _ := newHost(t)
	if err := h.Isolate(context.Background(), config.Network{Blocked: []string{"192.168.0.0/16"}}); err == nil {
		t.Fatal("Isolate must run the probe")
	}
}

func TestStats(t *testing.T) {
	h, f := newHost(t)
	f.out["stats --no-stream --no-trunc --format {{json .}}"] =
		`{"Name":"gh-runner-9000","CPUPerc":"150.00%","MemUsage":"1GiB / 8GiB","NetIO":"2kB / 1MB","BlockIO":"0B / 3MB"}` + "\n"
	gs, err := WithStats{h}.Runners(context.Background())
	if err != nil || len(gs) != 1 {
		t.Fatal(err)
	}
	g := gs[0]
	if g.MaxCPU != 2 || g.CPU != 0.75 || g.Mem != 1<<30 || g.MaxMem != 8<<30 || g.NetIn != 2000 || g.DiskWrite != 3e6 {
		t.Fatalf("%+v", g)
	}
}

// An ID whose old runner is still being destroyed (container gone, volumes being removed, state file
// still there) isn't handed out again: that destroy's last step would delete the new runner's state.
func TestNextFreeIDWaitsForDestroyToFinish(t *testing.T) {
	h, f := newHost(t)
	f.out[ps] = `{"Names":"gh-runner-9001"}` + "\n"
	_ = h.writeState(9000, state{Name: "old", Tags: []string{"gh-runner", "created-100"}})
	if id, err := h.NextFreeID(context.Background()); id != 9002 || err != nil {
		t.Fatalf("%d %v", id, err)
	}
	if err := h.Destroy(context.Background(), 9000); err != nil {
		t.Fatal(err)
	}
	if id, err := h.NextFreeID(context.Background()); id != 9000 || err != nil {
		t.Fatalf("after destroy: %d %v", id, err)
	}
}

func TestRunnersMarksContainersWithoutState(t *testing.T) {
	h, f := newHost(t)
	f.out[ps] = `{"ID":"a","Names":"gh-runner-9002","State":"exited","Labels":"gh-runner=1,gh-runner.id=9002","CreatedAt":"2026-12-23 11:19:14 -0600 CST"}` + "\n" +
		`{"ID":"b","Names":"gh-runner-9003","State":"exited","Labels":"gh-runner=1,gh-runner.id=9003","CreatedAt":"garbled"}` + "\n"
	gs, err := h.Runners(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(gs) != 2 || !gs[0].HasTag(pve.NoStateTag) || gs[0].TagValue("created") != "1798046354" ||
		gs[0].Status != "stopped" || !gs[1].HasTag(pve.NoStateTag) || gs[1].TagValue("created") != "" {
		t.Fatalf("runners: %+v", gs)
	}
}

func TestDestroyGuestWithoutState(t *testing.T) {
	h, f := newHost(t)
	ctx := context.Background()
	f.out[ps] = `{"Names":"gh-runner-9000","State":"exited","Labels":"gh-runner=1,gh-runner.id=9000"}` + "\n"
	g := pve.Guest{VMID: 9000, RawTags: "gh-runner;nostate;created-100"}
	// A state file appeared since the list: something newer holds the ID now.
	_ = h.writeState(9000, state{Name: "new", Tags: []string{"gh-runner", "created-200"}})
	if err := h.DestroyGuest(ctx, g); err != nil || len(f.calls) != 0 {
		t.Fatalf("%v %q", err, f.calls)
	}
	_ = os.Remove(h.statePath(9000))
	if err := h.DestroyGuest(ctx, g); err != nil || !slices.Contains(f.calls,
		"docker --host unix:///run/user/1001/docker.sock rm -f -v gh-runner-9000") {
		t.Fatalf("%v %q", err, f.calls)
	}
}
