package images

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"slices"
	"strings"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/dockerhost"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// On a Linux PC (backend docker) an image release becomes a local Docker image of the runner user's
// daemon: the same signed rootfs archive, imported with `docker import`. Runners boot it with systemd as
// the Proxmox containers boot their template.

// DockerRepo names every runner image; the tag is the release (<image>-<date>-<run>)[-<docker_images hash>].
const DockerRepo = "gh-runner-image"

// DockerImageLabel marks images this tool imported; prune only ever removes those.
const DockerImageLabel = "gh-runner.image"

// preloadName is the short-lived container that pulls docker_images into a seed volume.
const preloadName = "gh-runner-preload"

// DockerManager keeps the runner images of one PC. It shares release lookup and the signed download
// with Manager (whose Proxmox fields stay empty).
type DockerManager struct {
	*Manager
	D *dockerhost.Host
}

// DockerImageTag is a release's image tag, with the docker_images hash when there is a list.
func DockerImageTag(name, release string, dockerImages []string) string {
	tag := DockerRepo + ":" + relTag(release)
	if t := DockerTag(dockerImages); t != "" {
		tag += "-" + t
	}
	return tag
}

// SeedVolume holds the Docker images preloaded for an image tag; a runner's /var/lib/docker volume
// starts as a copy of it (dockerhost.Host.Configure).
func SeedVolume(imageTag string) string { return dockerhost.SeedVolume(imageTag) }

type dockerImage struct {
	Repository string `json:"Repository"`
	Tag        string `json:"Tag"`
	CreatedAt  string `json:"CreatedAt"`
}

func (i dockerImage) ref() string { return i.Repository + ":" + i.Tag }

func (i dockerImage) created() time.Time {
	t, _ := time.Parse("2006-01-02 15:04:05 -0700 MST", i.CreatedAt)
	return t
}

// ImagesCmd lists the images this tool imported.
func (m *DockerManager) ImagesCmd() pve.Cmd {
	return m.D.DockerCmd("image", "ls", "--filter", "label="+DockerImageLabel+"=1", "--format", "{{json .}}")
}

func (m *DockerManager) images(ctx context.Context) ([]dockerImage, error) {
	out, err := m.D.Output(ctx, m.ImagesCmd())
	if err != nil {
		return nil, err
	}
	var imgs []dockerImage
	sc := bufio.NewScanner(bytes.NewReader(out))
	for sc.Scan() {
		var i dockerImage
		if json.Unmarshal(sc.Bytes(), &i) == nil && i.Repository == DockerRepo && i.Tag != "<none>" {
			imgs = append(imgs, i)
		}
	}
	return imgs, sc.Err()
}

// newestLocal is the newest local image of name, for running offline.
func newestLocal(imgs []dockerImage, name string, dockerImages []string) string {
	var best *dockerImage
	suffix := ""
	if t := DockerTag(dockerImages); t != "" {
		suffix = "-" + t
	}
	for i := range imgs {
		img := &imgs[i]
		if !strings.HasPrefix(img.Tag, name+"-") || !strings.HasSuffix(img.Tag, suffix) {
			continue
		}
		if best == nil || img.created().After(best.created()) {
			best = img
		}
	}
	if best == nil {
		return ""
	}
	return best.ref()
}

// importScript decompresses the verified archive straight into docker import.
const importScript = `f=$1; host=$2; tag=$3; shift 3
zstd -dc -- "$f" | docker --host "$host" import "$@" - "$tag"`

// ImportCmd imports a verified rootfs archive as tag.
func (m *DockerManager) ImportCmd(archive, tag, name string) pve.Cmd {
	return pve.Cmd{Name: "sh", Args: []string{"-c", importScript, "import", archive, m.D.Docker, tag,
		"--change", "LABEL " + DockerImageLabel + "=1", "--change", "LABEL " + DockerImageLabel + ".name=" + name,
		"--change", "STOPSIGNAL SIGRTMIN+3", "--change", `CMD ["/sbin/init"]`}}
}

// Ensure returns the local image for a ref, downloading and importing it (and preloading docker_images
// into its seed volume) when needed. Offline, an unpinned ref falls back to the newest local image.
func (m *DockerManager) Ensure(ctx context.Context, ref Ref) (string, error) {
	syncMu.Lock()
	defer syncMu.Unlock()
	imgs, err := m.images(ctx)
	if err != nil {
		return "", err
	}
	have := func(tag string) bool {
		return slices.ContainsFunc(imgs, func(i dockerImage) bool { return i.ref() == tag })
	}
	rel, err := m.Resolve(ctx, ref)
	if err != nil {
		if ref.Release == "" {
			if tag := newestLocal(imgs, ref.Name, m.DockerImages); tag != "" {
				return tag, nil
			}
			if tag := newestLocal(imgs, ref.Name, nil); tag != "" {
				return tag, nil
			}
		}
		return "", err
	}
	want := DockerImageTag(ref.Name, rel.Tag, m.DockerImages)
	if have(want) {
		return want, nil
	}
	base := DockerImageTag(ref.Name, rel.Tag, nil)
	if !have(base) {
		archive, err := m.Fetch(ctx, rel, ref.Name)
		if err != nil {
			return "", err
		}
		if err := m.D.Exec(ctx, m.ImportCmd(archive, base, ref.Name)); err != nil {
			return "", fmt.Errorf("import %s: %w", rel.Tag, err)
		}
		// The image holds everything now; a re-import downloads again, which is rare.
		_ = os.Remove(archive)
	}
	if want == base {
		return base, nil
	}
	// As on Proxmox, a failed pull still leaves a working image: jobs pull what is missing themselves.
	if err := m.preload(ctx, base, SeedVolume(want)); err != nil {
		slog.Warn("docker images not preloaded; jobs will pull them", "image", base, "err", err)
		return base, nil
	}
	if err := m.D.Exec(ctx, m.D.DockerCmd("tag", base, want)); err != nil {
		return base, nil
	}
	return want, nil
}

// PreloadRunCmd starts the preload container on the seed volume; only fixed commands run in it.
func (m *DockerManager) PreloadRunCmd(image, seed string) pve.Cmd {
	args := []string{"run", "-d", "--name", preloadName, "--privileged", "--cgroupns", "private",
		"--tmpfs", "/run", "--tmpfs", "/run/lock", "--stop-signal", "SIGRTMIN+3", "--env", "container=docker"}
	args = append(args, dockerhost.VolumeArgs(seed, seed+"-containerd")...)
	for _, ns := range m.Nameservers {
		args = append(args, "--dns", ns)
	}
	return m.D.DockerCmd(append(args, image, "/sbin/init")...)
}

func (m *DockerManager) preload(ctx context.Context, image, seed string) error {
	// Fresh every time: a half-filled seed from an interrupted run must not be used.
	_ = m.D.Exec(ctx, m.D.DockerCmd("rm", "-f", preloadName))
	if err := m.D.Exec(ctx, m.D.DockerCmd("volume", "rm", "-f", seed, seed+"-containerd")); err != nil {
		return err
	}
	if err := m.D.Exec(ctx, m.PreloadRunCmd(image, seed)); err != nil {
		return err
	}
	pctx, cancel := context.WithTimeout(ctx, preloadTimeout)
	pullErr := m.D.Exec(pctx, m.D.DockerCmd(append([]string{"exec", preloadName, "sh", "-c", preloadScript, "preload"},
		m.DockerImages...)...))
	cancel()
	sctx, scancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer scancel()
	sealErr := m.D.Exec(sctx, m.D.DockerCmd("exec", preloadName, "sh", "-c", "systemctl stop docker.socket docker containerd; sync"))
	rmErr := m.D.Exec(sctx, m.D.DockerCmd("rm", "-f", preloadName))
	if err := errors.Join(pullErr, sealErr, rmErr); err != nil {
		_ = m.D.Exec(sctx, m.D.DockerCmd("volume", "rm", "-f", seed, seed+"-containerd"))
		return err
	}
	return nil
}

// dockerTagSafe is what a runner's from-<image> tag keeps of an image ref (provision's tag rule).
func dockerTagSafe(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(s) {
		if r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '-' || r == '_' || r == '.' {
			b.WriteRune(r)
		}
	}
	return b.String()
}

// DockerInUse returns the from- tags of runners, to keep their images.
func DockerInUse(runners []pve.Guest) []string {
	var out []string
	for _, g := range runners {
		if v := g.TagValue(FromTemplate); v != "" {
			out = append(out, v)
		}
	}
	return out
}

// Prune removes imported images (and their seed volumes) older than the retention period. It keeps the
// newest image of each name, every image a pinned ref names, and every image a runner was made from.
func (m *DockerManager) Prune(ctx context.Context, refs []Ref, inUse []string) ([]Removed, error) {
	syncMu.Lock()
	defer syncMu.Unlock()
	imgs, err := m.images(ctx)
	if err != nil {
		return nil, err
	}
	keep := map[string]bool{}
	names := map[string]bool{}
	for _, r := range refs {
		names[r.Name] = true
		if r.Release != "" {
			keep[DockerImageTag(r.Name, r.Release, nil)] = true
			keep[DockerImageTag(r.Name, r.Release, m.DockerImages)] = true
		}
	}
	for n := range names {
		keep[newestLocal(imgs, n, m.DockerImages)] = true
		keep[newestLocal(imgs, n, nil)] = true
	}
	used := map[string]bool{}
	for _, v := range inUse {
		used[v] = true
	}
	cutoff := m.now().Add(-m.Retention)
	var removed []Removed
	var errs []error
	for _, img := range imgs {
		ref := img.ref()
		if keep[ref] || used[dockerTagSafe(ref)] || img.created().After(cutoff) {
			continue
		}
		if err := m.D.Exec(ctx, m.D.DockerCmd("image", "rm", ref)); err != nil {
			errs = append(errs, err)
			continue
		}
		if err := m.D.Exec(ctx, m.D.DockerCmd("volume", "rm", "-f", SeedVolume(ref), SeedVolume(ref)+"-containerd")); err != nil {
			errs = append(errs, err)
		}
		removed = append(removed, Removed{"image " + ref, "older than images.retention_days"})
	}
	return removed, errors.Join(errs...)
}
