package dockerhost

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
)

// WithStats lists runners with their resource use from `docker stats`, for log shipping's usage
// samples. It is separate from Runners, which the autoscaler calls often and which needs no stats.
type WithStats struct{ *Host }

type statsEntry struct {
	Name     string `json:"Name"`
	CPUPerc  string `json:"CPUPerc"`
	MemUsage string `json:"MemUsage"`
	NetIO    string `json:"NetIO"`
	BlockIO  string `json:"BlockIO"`
}

func (w WithStats) Runners(ctx context.Context) ([]guest.Guest, error) {
	gs, err := w.Host.Runners(ctx)
	if err != nil || len(gs) == 0 {
		return gs, err
	}
	out, err := w.run(ctx, w.DockerCmd("stats", "--no-stream", "--no-trunc", "--format", "{{json .}}"))
	if err != nil {
		return gs, nil // usage is best effort; the runner list stands
	}
	byName := map[string]statsEntry{}
	sc := bufio.NewScanner(bytes.NewReader(out))
	for sc.Scan() {
		var e statsEntry
		if json.Unmarshal(sc.Bytes(), &e) == nil {
			byName[strings.TrimPrefix(e.Name, "/")] = e
		}
	}
	for i := range gs {
		e, ok := byName[Name(gs[i].VMID)]
		if !ok {
			continue
		}
		g := &gs[i]
		cpu, _ := strconv.ParseFloat(strings.TrimSuffix(e.CPUPerc, "%"), 64)
		// docker reports 100% per core; Proxmox's CPU is the share of MaxCPU, which docker stats lacks,
		// so MaxCPU is the cores in use rounded up and CPU the share of those.
		cores := cpu / 100
		if cores > 0 {
			g.MaxCPU = float64(int(cores) + 1)
			g.CPU = cores / g.MaxCPU
		}
		g.Mem, g.MaxMem = pair(e.MemUsage)
		g.NetIn, g.NetOut = pair(e.NetIO)
		g.DiskRead, g.DiskWrite = pair(e.BlockIO)
	}
	return gs, nil
}

// pair reads "1.5GiB / 8GiB" into bytes.
func pair(s string) (int64, int64) {
	a, b, _ := strings.Cut(s, "/")
	return size(a), size(b)
}

// size reads a docker size such as 12.3MiB, 4kB or 0B.
func size(s string) int64 {
	s = strings.TrimSpace(s)
	units := []struct {
		suffix string
		mult   float64
	}{{"KiB", 1 << 10}, {"MiB", 1 << 20}, {"GiB", 1 << 30}, {"TiB", 1 << 40},
		{"kB", 1e3}, {"KB", 1e3}, {"MB", 1e6}, {"GB", 1e9}, {"TB", 1e12}, {"B", 1}}
	for _, u := range units {
		if strings.HasSuffix(s, u.suffix) {
			f, err := strconv.ParseFloat(strings.TrimSuffix(s, u.suffix), 64)
			if err != nil {
				return 0
			}
			return int64(f * u.mult)
		}
	}
	return 0
}
