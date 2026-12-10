package images

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/dockerhost"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// dockerFake answers docker calls by their argv after the --host flag and records every call.
type dockerFake struct {
	out   map[string]string
	fail  map[string]bool
	calls []string
}

const sock = "unix:///run/user/1001/docker.sock"

func (f *dockerFake) Run(_ context.Context, name string, args ...string) ([]byte, error) {
	call := name + " " + strings.Join(args, " ")
	f.calls = append(f.calls, call)
	key := strings.TrimPrefix(call, "docker --host "+sock+" ")
	if f.fail[key] {
		return nil, errors.New("exit status 1")
	}
	return []byte(f.out[key]), nil
}

const lsKey = "image ls --filter label=gh-runner.image=1 --format {{json .}}"

func dockerFixture(t *testing.T) (*fixture, *DockerManager, *dockerFake) {
	f := newFixture(t)
	d := &dockerFake{out: map[string]string{}, fail: map[string]bool{}}
	m := &DockerManager{Manager: f.m, D: &dockerhost.Host{R: d, Docker: sock, IDRange: [2]int{9000, 9099}}}
	m.Host = nil
	return f, m, d
}

func TestDockerEnsureImportsTheVerifiedArchive(t *testing.T) {
	f, m, d := dockerFixture(t)
	f.publish("pve-runners-template-ubuntu-latest-20261008-2", "ubuntu-latest", now-100000, false)
	tag, err := m.Ensure(context.Background(), ParseRef("ubuntu-latest"))
	if err != nil {
		t.Fatal(err)
	}
	if tag != "gh-runner-image:ubuntu-latest-20261008-2" {
		t.Fatalf("tag %q", tag)
	}
	imp := d.calls[1]
	if !strings.HasPrefix(imp, "sh -c "+importScript+" import ") ||
		!strings.Contains(imp, "pve-runners-template-ubuntu-latest-20261008-2-amd64.tar.zst "+sock+" gh-runner-image:ubuntu-latest-20261008-2 "+
			"--change LABEL gh-runner.image=1 --change LABEL gh-runner.image.name=ubuntu-latest --change STOPSIGNAL SIGRTMIN+3 --change CMD [\"/sbin/init\"]") {
		t.Fatalf("import: %q", imp)
	}
	// Imported already: nothing is downloaded again.
	d.out[lsKey] = `{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20261008-2","CreatedAt":"2026-10-08 10:00:00 +0000 UTC"}`
	d.calls = nil
	if tag, err := m.Ensure(context.Background(), ParseRef("ubuntu-latest")); err != nil || tag != "gh-runner-image:ubuntu-latest-20261008-2" || len(d.calls) != 1 {
		t.Fatalf("%q %v %q", tag, err, d.calls)
	}
	if f.downloads.Load() != 1 {
		t.Fatalf("downloads %d", f.downloads.Load())
	}
}

func TestDockerEnsureRefusesATamperedArchive(t *testing.T) {
	f, m, d := dockerFixture(t)
	f.publish("pve-runners-template-ubuntu-latest-20261008-2", "ubuntu-latest", now-100000, true)
	if _, err := m.Ensure(context.Background(), ParseRef("ubuntu-latest")); err == nil {
		t.Fatal("a tampered archive must be refused")
	}
	for _, c := range d.calls {
		if strings.Contains(c, " import ") {
			t.Fatalf("nothing may be imported: %q", d.calls)
		}
	}
}

func TestDockerEnsurePreloadsIntoASeedVolume(t *testing.T) {
	f, m, d := dockerFixture(t)
	m.DockerImages = []string{"postgres:16"}
	f.publish("pve-runners-template-ubuntu-latest-20261008-2", "ubuntu-latest", now-100000, false)
	tag, err := m.Ensure(context.Background(), ParseRef("ubuntu-latest"))
	if err != nil {
		t.Fatal(err)
	}
	want := DockerImageTag("ubuntu-latest", "pve-runners-template-ubuntu-latest-20261008-2", m.DockerImages)
	if tag != want || !strings.HasPrefix(want, "gh-runner-image:ubuntu-latest-20261008-2-docker-") {
		t.Fatalf("tag %q, want %q", tag, want)
	}
	seed := SeedVolume(want)
	var docker []string
	for _, c := range d.calls {
		if k, ok := strings.CutPrefix(c, "docker --host "+sock+" "); ok {
			docker = append(docker, k)
		}
	}
	base := "gh-runner-image:ubuntu-latest-20261008-2"
	wantCalls := []string{lsKey, "rm -f gh-runner-preload", "volume rm -f " + seed + " " + seed + "-containerd",
		"run -d --name gh-runner-preload --privileged --cgroupns private --tmpfs /run --tmpfs /run/lock --stop-signal SIGRTMIN+3 " +
			"--env container=docker --volume " + seed + ":/var/lib/docker --volume " + seed + "-containerd:/var/lib/containerd " + base + " /sbin/init",
		"exec gh-runner-preload sh -c " + preloadScript + " preload postgres:16",
		"exec gh-runner-preload sh -c systemctl stop docker.socket docker containerd; sync",
		"rm -f gh-runner-preload", "tag " + base + " " + want}
	if !slices.Equal(docker, wantCalls) {
		t.Fatalf("docker calls:\n%q\nwant\n%q", docker, wantCalls)
	}
}

func TestDockerEnsureOfflineUsesTheNewestLocalImage(t *testing.T) {
	f, m, d := dockerFixture(t)
	f.offline = true
	d.out[lsKey] = `{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20261001-1","CreatedAt":"2026-10-01 10:00:00 +0000 UTC"}
{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20261008-2","CreatedAt":"2026-10-08 10:00:00 +0000 UTC"}`
	if tag, err := m.Ensure(context.Background(), ParseRef("ubuntu-latest")); err != nil || tag != "gh-runner-image:ubuntu-latest-20261008-2" {
		t.Fatalf("%q %v", tag, err)
	}
}

func TestDockerPrune(t *testing.T) {
	_, m, d := dockerFixture(t)
	old := time.Unix(now, 0).Add(-60 * 24 * time.Hour).UTC().Format("2006-01-02 15:04:05 -0700 MST")
	d.out[lsKey] = `{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20260801-1","CreatedAt":"` + old + `"}
{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20260802-1","CreatedAt":"` + old + `"}
{"Repository":"gh-runner-image","Tag":"ubuntu-latest-20260901-1","CreatedAt":"` + old[:4] + `-09-01 10:00:00 +0000 UTC"}`
	inUse := DockerInUse([]pve.Guest{{RawTags: "gh-runner;from-gh-runner-imageubuntu-latest-20260802-1"}})
	removed, err := m.Prune(context.Background(), []Ref{ParseRef("ubuntu-latest")}, inUse)
	if err != nil {
		t.Fatal(err)
	}
	if len(removed) != 1 || removed[0].What != "image gh-runner-image:ubuntu-latest-20260801-1" {
		t.Fatalf("removed %+v", removed)
	}
	if !slices.Contains(d.calls, "docker --host "+sock+" volume rm -f gh-runner-seed-ubuntu-latest-20260801-1 gh-runner-seed-ubuntu-latest-20260801-1-containerd") {
		t.Fatalf("calls %q", d.calls)
	}
}
