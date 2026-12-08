// Package availability decides whether a Linux PC takes new jobs now (machine.availability): always,
// only while the PC isn't busy with other work, or only inside set hours. Running jobs always finish;
// only new runners wait, and their jobs stay queued on GitHub until the PC is free again.
package availability

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/provision"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// Host reads the PC's counters and the runners' own use (dockerhost.WithStats).
type Host interface {
	Output(ctx context.Context, c pve.Cmd) ([]byte, error)
	Runners(ctx context.Context) ([]guest.Guest, error)
}

type Gate struct {
	M    config.Machine
	Host Host
	Now  func() time.Time

	mu   sync.Mutex
	prev cpuSample
}

type cpuSample struct{ busy, total uint64 }

// Check returns nil when the PC takes new jobs now, else why not, wrapping provision.ErrAtCapacity.
func (g *Gate) Check(ctx context.Context) error {
	switch g.M.Availability {
	case config.AvailableHours:
		start, end, err := config.ParseHours(g.M.Hours)
		if err != nil {
			return fmt.Errorf("%w: %v", provision.ErrAtCapacity, err)
		}
		now := g.now()
		if !InHours(now.Hour()*60+now.Minute(), start, end) {
			return fmt.Errorf("%w: outside the PC's hours %s", provision.ErrAtCapacity, g.M.Hours)
		}
	case config.AvailableIdle:
		cpu, mem, err := g.Busy(ctx)
		if err != nil {
			// Unknown counts as busy: the setting exists to keep the PC free for its user.
			return fmt.Errorf("%w: can't tell if the PC is busy: %v", provision.ErrAtCapacity, err)
		}
		if cpu > g.M.BusyCPUPercent || mem > g.M.BusyMemoryPercent {
			return fmt.Errorf("%w: the PC is busy (CPU %d%%, memory %d%% outside the runners)", provision.ErrAtCapacity, cpu, mem)
		}
	}
	return nil
}

func (g *Gate) now() time.Time {
	if g.Now != nil {
		return g.Now()
	}
	return time.Now()
}

// InHours reports whether minute m of the day is inside [start, end), a window that may wrap midnight.
func InHours(m, start, end int) bool {
	if start < end {
		return m >= start && m < end
	}
	return m >= start || m < end
}

// Busy is the share of all CPU and memory in use outside the runners, in percent. CPU is measured since
// the previous call (the first call compares with boot, a rough start).
func (g *Gate) Busy(ctx context.Context) (cpu, mem int, err error) {
	stat, err := g.Host.Output(ctx, pve.Cmd{Name: "cat", Args: []string{"/proc/stat"}})
	if err != nil {
		return 0, 0, err
	}
	meminfo, err := g.Host.Output(ctx, pve.MemInfoCmd())
	if err != nil {
		return 0, 0, err
	}
	s, cores, err := parseStat(stat)
	if err != nil {
		return 0, 0, err
	}
	runners, err := g.Host.Runners(ctx)
	if err != nil {
		return 0, 0, err
	}
	var runnerCores float64
	var runnerMem int64
	for _, r := range runners {
		runnerCores += r.CPU * r.MaxCPU
		runnerMem += r.Mem
	}
	g.mu.Lock()
	prev := g.prev
	g.prev = s
	g.mu.Unlock()
	if dt := s.total - prev.total; dt > 0 && cores > 0 {
		used := float64(s.busy-prev.busy) / float64(dt) * float64(cores)
		cpu = int(max(0, used-runnerCores) * 100 / float64(cores))
	}
	total, ok1 := field(meminfo, "MemTotal:")
	avail, ok2 := field(meminfo, "MemAvailable:")
	if !ok1 || !ok2 || total == 0 {
		return 0, 0, fmt.Errorf("/proc/meminfo lacks MemTotal or MemAvailable")
	}
	usedMem := (total-avail)<<10 - runnerMem
	mem = int(max(0, usedMem) * 100 / (total << 10))
	return cpu, mem, nil
}

// parseStat reads the aggregate cpu line of /proc/stat and counts the per-core lines.
func parseStat(b []byte) (cpuSample, int, error) {
	var s cpuSample
	cores := 0
	found := false
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) == 0 {
			continue
		}
		if f[0] == "cpu" && len(f) >= 5 {
			found = true
			for i, v := range f[1:] {
				n, _ := strconv.ParseUint(v, 10, 64)
				s.total += n
				// idle and iowait are the 4th and 5th fields.
				if i != 3 && i != 4 {
					s.busy += n
				}
			}
		} else if strings.HasPrefix(f[0], "cpu") {
			cores++
		}
	}
	if !found {
		return s, 0, fmt.Errorf("/proc/stat has no cpu line")
	}
	return s, cores, nil
}

func field(b []byte, key string) (int64, bool) {
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) >= 2 && f[0] == key {
			n, err := strconv.ParseInt(f[1], 10, 64)
			return n, err == nil
		}
	}
	return 0, false
}
