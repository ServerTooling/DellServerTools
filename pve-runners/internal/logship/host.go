package logship

import (
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// HostService is the service label of the machine's own health samples: each round, one line with label
// kind="host" and one line per busy process name with kind="process". Processes are lines of their own, not
// an array in the host line, because LogQL's json parser can't unwrap values inside arrays.
const HostService = "pve-runners-host"

// clockTicks is USER_HZ, the unit of /proc's CPU times; it is 100 on every Linux build Go targets here.
const clockTicks = 100

// HostHealth samples the machine the service runs on (CPU, memory, pressure, disks, network, the busiest
// processes) and the service's own process, from /proc. It needs no privileges: every value read is
// world-readable, which matters on a PC where the manager runs as an unprivileged user.
type HostHealth struct {
	Proc string // default /proc
	// Disks names the filesystems to report, such as "root" -> "/" and "data" -> the runner user's data folder.
	Disks   map[string]string
	Statfs  func(path string) (total, free uint64, err error) // default syscall.Statfs
	Version string
	Started time.Time
	// Top is how many processes each ranking (by CPU, by memory) keeps; default 10.
	Top int
	// Runtime reports the service's goroutines and heap; default the Go runtime's own.
	Runtime func() (goroutines int, heap uint64)

	prev *hostCounters
}

type hostCounters struct {
	at                time.Time
	cpuBusy, cpuTotal int64
	cpuIOWait         int64
	netIn, netOut     int64
	self              int64
	procs             map[int]int64 // pid -> utime+stime ticks
}

type hostSample struct {
	CPUCount     int     `json:"cpu_count"`
	CPUBusyPct   float64 `json:"cpu_busy_pct"`
	CPUIOWaitPct float64 `json:"cpu_iowait_pct"`
	Load1        float64 `json:"load1"`
	Load5        float64 `json:"load5"`
	Load15       float64 `json:"load15"`
	ProcsRunning int64   `json:"procs_running"`
	ProcsBlocked int64   `json:"procs_blocked"`
	ProcsTotal   int64   `json:"procs_total"`
	MemTotal     int64   `json:"mem_total_bytes"`
	MemAvailable int64   `json:"mem_available_bytes"`
	SwapTotal    int64   `json:"swap_total_bytes"`
	SwapFree     int64   `json:"swap_free_bytes"`
	// PSI is each resource's pressure over the last 10 s, as the share of time (percent) tasks stalled on it.
	PSI       *psiSample `json:"psi,omitempty"`
	NetInBps  float64    `json:"net_in_bps"`
	NetOutBps float64    `json:"net_out_bps"`
	// Disks is keyed by name, so LogQL's json parser flattens it to disks_root_free_bytes and so on.
	Disks   map[string]diskUsage `json:"disks,omitempty"`
	UptimeS int64                `json:"uptime_s"`
	Agent   agentSample          `json:"agent"`
}

type psiSample struct {
	CPUSome float64 `json:"cpu_some"`
	MemSome float64 `json:"mem_some"`
	MemFull float64 `json:"mem_full"`
	IOSome  float64 `json:"io_some"`
	IOFull  float64 `json:"io_full"`
}

type diskUsage struct {
	Total uint64 `json:"total_bytes"`
	Free  uint64 `json:"free_bytes"`
}

// agentSample is the service's own process.
type agentSample struct {
	Version    string  `json:"version"`
	UptimeS    int64   `json:"uptime_s"`
	CPUPct     float64 `json:"cpu_pct"`
	RSS        int64   `json:"rss_bytes"`
	Threads    int64   `json:"threads"`
	FDs        int     `json:"fds"`
	Goroutines int     `json:"goroutines"`
	Heap       uint64  `json:"heap_bytes"`
}

// procGroup is every process with one name. Only names are sent, never command lines, which can hold
// tokens and personal paths; CPUPct is percent of one core, as top shows it.
type procGroup struct {
	Name   string  `json:"name"`
	Count  int     `json:"count"`
	CPUPct float64 `json:"cpu_pct"`
	RSS    int64   `json:"rss_bytes"`
}

// procStat is what one /proc/<pid>/stat line gives.
type procStat struct {
	name    string
	ticks   int64
	threads int64
	rss     int64 // bytes
}

// sample reads one health line and the busiest processes: the union of the top by CPU and the top by
// memory. Rates (CPU shares, network, process CPU) need the previous sample, so the first one after a
// start carries them as 0.
func (h *HostHealth) sample(now time.Time) (hostSample, []procGroup) {
	proc := h.Proc
	if proc == "" {
		proc = "/proc"
	}
	read := func(name string) string {
		b, _ := os.ReadFile(filepath.Join(proc, name))
		return string(b)
	}
	var s hostSample
	c := &hostCounters{at: now, procs: map[int]int64{}}

	cpuLine, rest, _ := strings.Cut(read("stat"), "\n")
	if f := strings.Fields(cpuLine); len(f) > 5 && f[0] == "cpu" {
		var total int64
		for i, v := range f[1:] {
			if i >= 8 { // guest and guest_nice are already counted in user and nice
				break
			}
			n, _ := strconv.ParseInt(v, 10, 64)
			total += n
		}
		idle, _ := strconv.ParseInt(f[4], 10, 64)
		c.cpuIOWait, _ = strconv.ParseInt(f[5], 10, 64)
		c.cpuTotal, c.cpuBusy = total, total-idle-c.cpuIOWait
	}
	for _, ln := range strings.Split(rest, "\n") {
		f := strings.Fields(ln)
		if len(f) < 2 {
			continue
		}
		switch {
		case strings.HasPrefix(f[0], "cpu"):
			s.CPUCount++
		case f[0] == "procs_running":
			s.ProcsRunning, _ = strconv.ParseInt(f[1], 10, 64)
		case f[0] == "procs_blocked":
			s.ProcsBlocked, _ = strconv.ParseInt(f[1], 10, 64)
		}
	}
	if f := strings.Fields(read("loadavg")); len(f) >= 4 {
		s.Load1, _ = strconv.ParseFloat(f[0], 64)
		s.Load5, _ = strconv.ParseFloat(f[1], 64)
		s.Load15, _ = strconv.ParseFloat(f[2], 64)
		if _, total, ok := strings.Cut(f[3], "/"); ok {
			s.ProcsTotal, _ = strconv.ParseInt(total, 10, 64)
		}
	}
	mem := meminfo(read("meminfo"))
	s.MemTotal, s.MemAvailable, s.SwapTotal, s.SwapFree = mem["MemTotal"], mem["MemAvailable"], mem["SwapTotal"], mem["SwapFree"]
	if cpu, memP, io := read("pressure/cpu"), read("pressure/memory"), read("pressure/io"); cpu != "" || memP != "" || io != "" {
		s.PSI = &psiSample{CPUSome: psi(cpu, "some"), MemSome: psi(memP, "some"), MemFull: psi(memP, "full"),
			IOSome: psi(io, "some"), IOFull: psi(io, "full")}
	}
	c.netIn, c.netOut = netDev(read("net/dev"))
	if f := strings.Fields(read("uptime")); len(f) > 0 {
		up, _ := strconv.ParseFloat(f[0], 64)
		s.UptimeS = int64(up)
	}

	names := make([]string, 0, len(h.Disks))
	for n := range h.Disks {
		names = append(names, n)
	}
	sort.Strings(names)
	statfs := h.Statfs
	if statfs == nil {
		statfs = sysStatfs
	}
	for _, n := range names {
		if total, free, err := statfs(h.Disks[n]); err == nil {
			if s.Disks == nil {
				s.Disks = map[string]diskUsage{}
			}
			s.Disks[n] = diskUsage{total, free}
		}
	}

	// Processes.
	groups := map[string]*procGroup{}
	entries, _ := os.ReadDir(proc)
	var secs float64
	if h.prev != nil {
		secs = now.Sub(h.prev.at).Seconds()
	}
	for _, e := range entries {
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		st, ok := parseProcStat(read(e.Name() + "/stat"))
		if !ok {
			continue // exited while being read
		}
		c.procs[pid] = st.ticks
		g := groups[st.name]
		if g == nil {
			g = &procGroup{Name: st.name}
			groups[st.name] = g
		}
		g.Count++
		g.RSS += st.rss
		if p, seen := h.prev.procTicks(pid); seen && secs > 0 && st.ticks >= p {
			g.CPUPct += float64(st.ticks-p) / clockTicks / secs * 100
		}
	}
	busiest := top(groups, h.topN())

	// The service itself.
	a := agentSample{Version: h.Version}
	if !h.Started.IsZero() {
		a.UptimeS = int64(now.Sub(h.Started).Seconds())
	}
	if st, ok := parseProcStat(read("self/stat")); ok {
		c.self = st.ticks
		a.RSS, a.Threads = st.rss, st.threads
		if h.prev != nil && secs > 0 && st.ticks >= h.prev.self {
			a.CPUPct = round(float64(st.ticks-h.prev.self) / clockTicks / secs * 100)
		}
	}
	if fds, err := os.ReadDir(filepath.Join(proc, "self/fd")); err == nil {
		a.FDs = len(fds)
	}
	rt := h.Runtime
	if rt == nil {
		rt = goRuntime
	}
	a.Goroutines, a.Heap = rt()
	s.Agent = a

	if p := h.prev; p != nil && secs > 0 {
		if dt := c.cpuTotal - p.cpuTotal; dt > 0 && c.cpuBusy >= p.cpuBusy {
			s.CPUBusyPct = round(float64(c.cpuBusy-p.cpuBusy) / float64(dt) * 100)
			s.CPUIOWaitPct = round(float64(max(c.cpuIOWait-p.cpuIOWait, 0)) / float64(dt) * 100)
		}
		s.NetInBps, s.NetOutBps = rate(p.netIn, c.netIn, secs), rate(p.netOut, c.netOut, secs)
	}
	h.prev = c
	return s, busiest
}

func (c *hostCounters) procTicks(pid int) (int64, bool) {
	if c == nil {
		return 0, false
	}
	t, ok := c.procs[pid]
	return t, ok
}

func (h *HostHealth) topN() int {
	if h.Top > 0 {
		return h.Top
	}
	return 10
}

// streams are this round's health line and process lines.
func (h *HostHealth) streams(now time.Time, hostID string) []stream {
	s, procs := h.sample(now)
	ts := strconv.FormatInt(now.UnixNano(), 10)
	line, _ := json.Marshal(s)
	out := []stream{{map[string]string{"service": HostService, "host": hostID, "kind": "host"}, [][2]string{{ts, string(line)}}}}
	if len(procs) > 0 {
		ps := stream{Stream: map[string]string{"service": HostService, "host": hostID, "kind": "process"}}
		for _, p := range procs {
			line, _ := json.Marshal(p)
			ps.Values = append(ps.Values, [2]string{ts, string(line)})
		}
		out = append(out, ps)
	}
	return out
}

// top keeps the n groups using the most CPU and the n using the most memory, busiest CPU first.
func top(groups map[string]*procGroup, n int) []procGroup {
	all := make([]procGroup, 0, len(groups))
	for _, g := range groups {
		g.CPUPct = round(g.CPUPct)
		all = append(all, *g)
	}
	keep := map[string]bool{}
	sort.Slice(all, func(i, j int) bool {
		return all[i].RSS > all[j].RSS || all[i].RSS == all[j].RSS && all[i].Name < all[j].Name
	})
	for i := 0; i < len(all) && i < n; i++ {
		keep[all[i].Name] = true
	}
	sort.Slice(all, func(i, j int) bool {
		if all[i].CPUPct != all[j].CPUPct {
			return all[i].CPUPct > all[j].CPUPct
		}
		return all[i].RSS > all[j].RSS || all[i].RSS == all[j].RSS && all[i].Name < all[j].Name
	})
	var out []procGroup
	for i, g := range all {
		if (i < n && g.CPUPct > 0) || keep[g.Name] {
			out = append(out, g)
		}
	}
	return out
}

// parseProcStat reads /proc/<pid>/stat. The name sits in parentheses and may itself hold spaces or
// parentheses, so the fields after it are found from the last ")".
func parseProcStat(line string) (procStat, bool) {
	open, end := strings.IndexByte(line, '('), strings.LastIndexByte(line, ')')
	if open < 0 || end < open {
		return procStat{}, false
	}
	f := strings.Fields(line[end+1:])
	// f[0] is field 3 (state): utime is field 14, stime 15, num_threads 20, rss (pages) 24.
	if len(f) < 22 {
		return procStat{}, false
	}
	n := func(i int) int64 { v, _ := strconv.ParseInt(f[i-3], 10, 64); return v }
	return procStat{name: line[open+1 : end], ticks: n(14) + n(15), threads: n(20), rss: n(24) * int64(os.Getpagesize())}, true
}

// meminfo reads /proc/meminfo into bytes.
func meminfo(s string) map[string]int64 {
	m := map[string]int64{}
	for _, ln := range strings.Split(s, "\n") {
		k, v, ok := strings.Cut(ln, ":")
		if !ok {
			continue
		}
		f := strings.Fields(v)
		if len(f) == 0 {
			continue
		}
		n, err := strconv.ParseInt(f[0], 10, 64)
		if err != nil {
			continue
		}
		if len(f) > 1 && f[1] == "kB" {
			n *= 1024
		}
		m[k] = n
	}
	return m
}

// psi reads avg10 of the "some" or "full" line of a /proc/pressure file.
func psi(s, kind string) float64 {
	for _, ln := range strings.Split(s, "\n") {
		f := strings.Fields(ln)
		if len(f) < 2 || f[0] != kind {
			continue
		}
		if v, ok := strings.CutPrefix(f[1], "avg10="); ok {
			x, _ := strconv.ParseFloat(v, 64)
			return x
		}
	}
	return 0
}

// netDev sums received and sent bytes of the machine's real interfaces. Loopback, and the bridges and
// veth pairs of containers, are left out: runner traffic crosses those and the uplink, and would count twice.
func netDev(s string) (in, out int64) {
	for _, ln := range strings.Split(s, "\n") {
		name, rest, ok := strings.Cut(ln, ":")
		if !ok {
			continue
		}
		name = strings.TrimSpace(name)
		if name == "lo" || strings.HasPrefix(name, "veth") || strings.HasPrefix(name, "docker") ||
			strings.HasPrefix(name, "br-") || strings.HasPrefix(name, "vmbr") || strings.HasPrefix(name, "fwbr") ||
			strings.HasPrefix(name, "fwpr") || strings.HasPrefix(name, "fwln") || strings.HasPrefix(name, "tap") {
			continue
		}
		f := strings.Fields(rest)
		if len(f) < 9 {
			continue
		}
		rx, _ := strconv.ParseInt(f[0], 10, 64)
		tx, _ := strconv.ParseInt(f[8], 10, 64)
		in, out = in+rx, out+tx
	}
	return in, out
}

func sysStatfs(path string) (uint64, uint64, error) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(path, &st); err != nil {
		return 0, 0, err
	}
	// Bavail, not Bfree: what an unprivileged writer such as the runner user can still use.
	return st.Blocks * uint64(st.Bsize), st.Bavail * uint64(st.Bsize), nil
}

func goRuntime() (int, uint64) {
	var m runtime.MemStats
	runtime.ReadMemStats(&m)
	return runtime.NumGoroutine(), m.HeapAlloc
}
