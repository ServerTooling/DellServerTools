package logship

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

// fakeProc writes a minimal /proc. ticks sets each pid's utime (stime stays 0); names maps pid -> comm.
type fakeProc struct {
	t    *testing.T
	root string
}

func newFakeProc(t *testing.T) *fakeProc {
	p := &fakeProc{t, t.TempDir()}
	p.write("loadavg", "3.50 2.25 1.00 4/812 4242\n")
	p.write("meminfo", "MemTotal:       49152000 kB\nMemFree:         1000 kB\nMemAvailable:   40960000 kB\n"+
		"SwapTotal:       8192000 kB\nSwapFree:        8000000 kB\n")
	p.write("pressure/cpu", "some avg10=12.50 avg60=3.00 avg300=1.00 total=1\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n")
	p.write("pressure/memory", "some avg10=1.25 avg60=0 avg300=0 total=1\nfull avg10=0.50 avg60=0 avg300=0 total=1\n")
	p.write("pressure/io", "some avg10=40.00 avg60=0 avg300=0 total=1\nfull avg10=30.00 avg60=0 avg300=0 total=1\n")
	p.write("uptime", "86400.52 100000.00\n")
	p.write("self/fd/0", "")
	p.write("self/fd/1", "")
	p.write("self/fd/2", "")
	return p
}

func (p *fakeProc) write(name, body string) {
	path := filepath.Join(p.root, name)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		p.t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
		p.t.Fatal(err)
	}
}

// cpu writes /proc/stat: busy user ticks, idle and iowait, over 4 CPUs.
func (p *fakeProc) cpu(user, idle, iowait int) {
	p.write("stat", fmt.Sprintf("cpu  %d 0 0 %d %d 0 0 0 0 0\ncpu0 1 0 0 1 0 0 0 0 0 0\ncpu1 1 0 0 1 0 0 0 0 0 0\n"+
		"cpu2 1 0 0 1 0 0 0 0 0 0\ncpu3 1 0 0 1 0 0 0 0 0 0\nintr 1\nprocs_running 4\nprocs_blocked 2\n", user, idle, iowait))
}

func (p *fakeProc) net(rx, tx int) {
	p.write("net/dev", "Inter-|   Receive                                                |  Transmit\n"+
		" face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n"+
		fmt.Sprintf("    lo: 999999 1 0 0 0 0 0 0 999999 1 0 0 0 0 0 0\n  eno1: %d 1 0 0 0 0 0 0 %d 1 0 0 0 0 0 0\n", rx, tx)+
		"veth12: 5000 1 0 0 0 0 0 0 5000 1 0 0 0 0 0 0\n")
}

// proc writes /proc/<pid>/stat; rssPages is in pages.
func (p *fakeProc) proc(pid string, name string, utime, threads, rssPages int) {
	p.write(pid+"/stat", fmt.Sprintf("%s (%s) S 1 1 1 0 -1 0 0 0 0 0 %d 0 0 0 20 0 %d 0 100 1000 %d 0 0\n",
		pid, name, utime, threads, rssPages))
}

func TestHostHealthSample(t *testing.T) {
	p := newFakeProc(t)
	p.cpu(1000, 3000, 0)
	p.net(1_000_000, 500_000)
	page := os.Getpagesize()
	p.proc("10", "node", 100, 11, 1000)
	p.proc("11", "node", 50, 11, 500)
	p.proc("20", "dockerd", 0, 30, 2000)
	p.proc("30", "weird (name) x", 0, 1, 10)
	p.proc("self", "gh-runner-manag", 200, 12, 300)
	started := now.Add(-time.Hour)
	h := &HostHealth{Proc: p.root, Disks: map[string]string{"root": "/", "data": "/data"}, Version: "2027.01.3", Started: started,
		Statfs: func(path string) (uint64, uint64, error) {
			if path == "/" {
				return 100 << 30, 40 << 30, nil
			}
			return 1000 << 30, 700 << 30, nil
		},
		Runtime: func() (int, uint64) { return 42, 8 << 20 }}

	first, _ := h.sample(now)
	if first.CPUBusyPct != 0 || first.NetInBps != 0 || first.Agent.CPUPct != 0 {
		t.Errorf("first sample has rates: %+v", first)
	}

	// Ten seconds later: 4 CPUs x 10 s = 4000 ticks, 1000 busy and 400 waiting on I/O; node used 1.5 cores.
	p.cpu(2000, 5600, 400)
	p.net(2_000_000, 600_000)
	p.proc("10", "node", 1100, 11, 1000)
	p.proc("11", "node", 550, 11, 500)
	p.proc("self", "gh-runner-manag", 220, 12, 300)
	got, procs := h.sample(now.Add(10 * time.Second))

	want := hostSample{CPUCount: 4, CPUBusyPct: 25, CPUIOWaitPct: 10, Load1: 3.5, Load5: 2.25, Load15: 1,
		ProcsRunning: 4, ProcsBlocked: 2, ProcsTotal: 812,
		MemTotal: 49152000 * 1024, MemAvailable: 40960000 * 1024, SwapTotal: 8192000 * 1024, SwapFree: 8000000 * 1024,
		PSI:      &psiSample{CPUSome: 12.5, MemSome: 1.25, MemFull: 0.5, IOSome: 40, IOFull: 30},
		NetInBps: 100_000, NetOutBps: 10_000,
		Disks:   map[string]diskUsage{"data": {1000 << 30, 700 << 30}, "root": {100 << 30, 40 << 30}},
		UptimeS: 86400,
		Agent: agentSample{Version: "2027.01.3", UptimeS: 3610, CPUPct: 2, RSS: int64(300 * page), Threads: 12, FDs: 3,
			Goroutines: 42, Heap: 8 << 20},
	}
	if !reflect.DeepEqual(got, want) {
		gj, _ := json.MarshalIndent(got, "", " ")
		wj, _ := json.MarshalIndent(want, "", " ")
		t.Errorf("sample\n got %s\nwant %s", gj, wj)
	}
	wantProcs := []procGroup{
		{Name: "node", Count: 2, CPUPct: 150, RSS: int64(1500 * page)},
		{Name: "dockerd", Count: 1, RSS: int64(2000 * page)},
		// The name is read up to the last ")", and only numeric entries are processes ("self" is not).
		{Name: "weird (name) x", Count: 1, RSS: int64(10 * page)},
	}
	if !reflect.DeepEqual(procs, wantProcs) {
		t.Errorf("processes\n got %+v\nwant %+v", procs, wantProcs)
	}
}

func TestHostHealthTopKeepsBusiestByCPUAndByMemory(t *testing.T) {
	groups := map[string]*procGroup{
		"a": {Name: "a", CPUPct: 90, RSS: 1},
		"b": {Name: "b", CPUPct: 50, RSS: 2},
		"c": {Name: "c", CPUPct: 0, RSS: 900},
		"d": {Name: "d", CPUPct: 0, RSS: 800},
		"e": {Name: "e", CPUPct: 10, RSS: 3},
	}
	var names []string
	for _, g := range top(groups, 2) {
		names = append(names, g.Name)
	}
	// Top 2 by CPU (a, b) and top 2 by memory (c, d); e is in neither.
	if want := []string{"a", "b", "c", "d"}; !reflect.DeepEqual(names, want) {
		t.Errorf("top %v, want %v", names, want)
	}
}

func TestHostHealthShippedAsItsOwnStreams(t *testing.T) {
	s, f, l := setup(t)
	quiet(f.Outputs)
	p := newFakeProc(t)
	p.cpu(1, 1, 0)
	p.proc("10", "dockerd", 0, 30, 2000)
	s.Health = &HostHealth{Proc: p.root, Statfs: func(string) (uint64, uint64, error) { return 0, 0, fmt.Errorf("none") },
		Runtime: func() (int, uint64) { return 1, 1 }}
	if err := s.Once(context.Background()); err != nil {
		t.Fatal(err)
	}
	lines := map[string][]string{} // kind -> lines
	for _, st := range l.pushes[0]["streams"].([]any) {
		labels := st.(map[string]any)["stream"].(map[string]any)
		if labels["service"] != HostService {
			continue
		}
		kind, _ := labels["kind"].(string)
		if want := map[string]any{"service": "pve-runners-host", "host": "pve1", "kind": kind}; !reflect.DeepEqual(labels, want) {
			t.Errorf("labels %v", labels)
		}
		for _, v := range st.(map[string]any)["values"].([]any) {
			lines[kind] = append(lines[kind], v.([]any)[1].(string))
		}
	}
	if len(lines["host"]) != 1 || len(lines["process"]) != 1 {
		t.Fatalf("host health lines %v", lines)
	}
	var smp hostSample
	if err := json.Unmarshal([]byte(lines["host"][0]), &smp); err != nil || smp.CPUCount != 4 || smp.Disks != nil {
		t.Errorf("host line %s (%v)", lines["host"][0], err)
	}
	want := fmt.Sprintf(`{"name":"dockerd","count":1,"cpu_pct":0,"rss_bytes":%d}`, 2000*os.Getpagesize())
	if lines["process"][0] != want {
		t.Errorf("process line %s, want %s", lines["process"][0], want)
	}
}

func TestParseProcStatRejectsTruncatedLines(t *testing.T) {
	if _, ok := parseProcStat("12 (x) S 1 2"); ok {
		t.Error("truncated stat line accepted")
	}
	if _, ok := parseProcStat(""); ok {
		t.Error("empty stat accepted")
	}
}
