package availability

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/provision"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

type host struct {
	stat, meminfo string
	runners       []guest.Guest
}

func (h *host) Output(_ context.Context, c pve.Cmd) ([]byte, error) {
	if c.Args[0] == "/proc/stat" {
		return []byte(h.stat), nil
	}
	return []byte(h.meminfo), nil
}

func (h *host) Runners(context.Context) ([]guest.Guest, error) { return h.runners, nil }

func TestInHours(t *testing.T) {
	for _, c := range []struct {
		m, s, e int
		want    bool
	}{{23 * 60, 22 * 60, 7 * 60, true}, {6 * 60, 22 * 60, 7 * 60, true}, {7 * 60, 22 * 60, 7 * 60, false},
		{12 * 60, 9 * 60, 17 * 60, true}, {17 * 60, 9 * 60, 17 * 60, false}} {
		if got := InHours(c.m, c.s, c.e); got != c.want {
			t.Errorf("InHours(%d, %d, %d) = %v", c.m, c.s, c.e, got)
		}
	}
}

func TestHours(t *testing.T) {
	g := &Gate{M: config.Machine{Availability: config.AvailableHours, Hours: "22:00-07:00"},
		Now: func() time.Time { return time.Date(2026, 12, 8, 14, 0, 0, 0, time.Local) }}
	if err := g.Check(context.Background()); !errors.Is(err, provision.ErrAtCapacity) {
		t.Fatalf("afternoon: %v", err)
	}
	g.Now = func() time.Time { return time.Date(2026, 12, 8, 23, 30, 0, 0, time.Local) }
	if err := g.Check(context.Background()); err != nil {
		t.Fatal(err)
	}
	g.M.Availability = config.AvailableAlways
	g.Now = func() time.Time { return time.Date(2026, 12, 8, 14, 0, 0, 0, time.Local) }
	if err := g.Check(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestIdleSubtractsTheRunners(t *testing.T) {
	// 4 cores. Between the samples 400 ticks pass, 300 of them busy: 3 cores in use.
	h := &host{stat: "cpu  100 0 100 800 0 0 0 0\ncpu0 1\ncpu1 1\ncpu2 1\ncpu3 1\n",
		meminfo: "MemTotal: 16000000 kB\nMemAvailable: 8000000 kB\n"}
	g := &Gate{M: config.Machine{Availability: config.AvailableIdle, BusyCPUPercent: 50, BusyMemoryPercent: 85}, Host: h}
	if _, _, err := g.Busy(context.Background()); err != nil {
		t.Fatal(err)
	}
	h.stat = "cpu  250 0 250 900 0 0 0 0\ncpu0 1\ncpu1 1\ncpu2 1\ncpu3 1\n"
	// Without runners, 3 of 4 cores are someone else's: busy.
	if err := g.Check(context.Background()); !errors.Is(err, provision.ErrAtCapacity) {
		t.Fatalf("busy PC: %v", err)
	}
	// The same load, 2.5 cores of it a runner's: the PC's own use is 0.5 cores, 12%.
	h.stat = "cpu  400 0 400 1000 0 0 0 0\ncpu0 1\ncpu1 1\ncpu2 1\ncpu3 1\n"
	h.runners = []guest.Guest{{CPU: 0.5, MaxCPU: 5, Mem: 4 << 30}}
	cpu, mem, err := g.Busy(context.Background())
	if err != nil || cpu != 12 || mem >= 50 {
		t.Fatalf("cpu %d mem %d err %v", cpu, mem, err)
	}
}
