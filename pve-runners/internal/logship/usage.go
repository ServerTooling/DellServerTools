package logship

import (
	"encoding/json"
	"strconv"
	"strings"
	"time"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// UsageService is the service label of usage samples. They are kept apart from {service="pve-runners"}
// so reading the logs doesn't mean scrolling past a sample per runner every round.
const UsageService = "pve-runners-usage"

// Job is what a usage sample records about the job a runner is running.
type Job struct {
	Repo, Name, Workflow string
	RunID                int64
}

// sample is one usage line. Sizes are bytes; the I/O rates are bytes per second since the previous
// sample of the same guest.
type sample struct {
	CPUCores     float64 `json:"cpu_cores"`
	CPULimit     float64 `json:"cpu_limit"`
	MemBytes     int64   `json:"mem_bytes"`
	MemLimit     int64   `json:"mem_limit_bytes"`
	DiskBytes    int64   `json:"disk_bytes"`
	DiskLimit    int64   `json:"disk_limit_bytes"`
	NetInBps     float64 `json:"net_in_bps"`
	NetOutBps    float64 `json:"net_out_bps"`
	DiskReadBps  float64 `json:"disk_read_bps"`
	DiskWriteBps float64 `json:"disk_write_bps"`
	// TCP is how its TCP counters changed since the previous sample; absent when they couldn't be read.
	TCP      *tcpSample `json:"tcp,omitempty"`
	Job      string     `json:"job,omitempty"`
	Workflow string     `json:"workflow,omitempty"`
	RunID    int64      `json:"run_id,omitempty"`
}

// counters is what a guest's previous sample needs to turn the next one into rates.
type counters struct {
	at                                time.Time
	netIn, netOut, diskRead, diskWrit int64
	tcp                               map[string]int64
}

// usage builds one stream per running runner from the guest list Proxmox already reported and the TCP
// counters read from each guest (parseNetStats; a guest missing from tcp is sampled without them).
func (s *Shipper) usage(runners []pve.Guest, tcp map[int]map[string]int64) []stream {
	now := s.Now()
	next := map[int]counters{}
	var out []stream
	for _, g := range runners {
		if g.Status != "running" {
			continue
		}
		c := counters{now, g.NetIn, g.NetOut, g.DiskRead, g.DiskWrite, tcp[g.VMID]}
		next[g.VMID] = c
		smp := sample{CPUCores: round(g.CPU * g.MaxCPU), CPULimit: g.MaxCPU, MemBytes: g.Mem, MemLimit: g.MaxMem,
			DiskBytes: g.Disk, DiskLimit: g.MaxDisk}
		if p, ok := s.prev[g.VMID]; ok {
			if secs := now.Sub(p.at).Seconds(); secs > 0 {
				smp.NetInBps, smp.NetOutBps = rate(p.netIn, c.netIn, secs), rate(p.netOut, c.netOut, secs)
				smp.DiskReadBps, smp.DiskWriteBps = rate(p.diskRead, c.diskRead, secs), rate(p.diskWrit, c.diskWrit, secs)
			}
			if len(p.tcp) > 0 && len(c.tcp) > 0 {
				smp.TCP = tcpDelta(p.tcp, c.tcp)
			}
		}
		labels := map[string]string{"service": UsageService, "host": s.HostID, "vmid": strconv.Itoa(g.VMID),
			"runner": g.Name, "pool": g.TagValue("pool")}
		if s.Jobs != nil {
			if j, ok := s.Jobs(g.Name); ok {
				// The repo is a label so dashboards can filter on it cheaply; job names and run IDs are
				// many and short-lived, so they stay in the line.
				labels["repo"] = j.Repo
				smp.Job, smp.Workflow, smp.RunID = j.Name, j.Workflow, j.RunID
			}
		}
		line, _ := json.Marshal(smp)
		out = append(out, stream{labels, [][2]string{{strconv.FormatInt(now.UnixNano(), 10), string(line)}}})
	}
	s.prev = next
	return out
}

// rate is bytes per second between two readings of a counter; a counter that went down was reset.
func rate(from, to int64, secs float64) float64 {
	if to < from {
		return 0
	}
	return round(float64(to-from) / secs)
}

func round(f float64) float64 { return float64(int64(f*100+0.5)) / 100 }

// tcpSample is how a guest's TCP counters changed since its previous sample: resets of established
// connections (a peer, or a box on the path, sending RST counts here), resets the guest sent,
// retransmitted segments and retransmission timeouts.
type tcpSample struct {
	EstabResets int64 `json:"estab_resets"`
	OutRsts     int64 `json:"out_rsts"`
	RetransSegs int64 `json:"retrans_segs"`
	Timeouts    int64 `json:"timeouts"`
}

func tcpDelta(prev, cur map[string]int64) *tcpSample {
	d := func(k string) int64 {
		if v := cur[k] - prev[k]; v > 0 {
			return v
		}
		return 0 // unchanged, or the counter was reset
	}
	return &tcpSample{d("Tcp.EstabResets"), d("Tcp.OutRsts"), d("Tcp.RetransSegs"), d("TcpExt.TCPTimeouts")}
}

// parseNetStats reads /proc/net/snmp and /proc/net/netstat, where each group is a line of names followed
// by a line of values with the same "Group:" prefix, into "Group.Name" -> value.
func parseNetStats(out []byte) map[string]int64 {
	m := map[string]int64{}
	lines := strings.Split(string(out), "\n")
	for i := 0; i+1 < len(lines); i++ {
		names, vals := strings.Fields(lines[i]), strings.Fields(lines[i+1])
		if len(names) < 2 || len(names) != len(vals) || names[0] != vals[0] || !strings.HasSuffix(names[0], ":") {
			continue
		}
		if _, err := strconv.ParseInt(vals[1], 10, 64); err != nil {
			continue // two header lines in a row: this pair is not names + values
		}
		group := strings.TrimSuffix(names[0], ":")
		for j := 1; j < len(names); j++ {
			if v, err := strconv.ParseInt(vals[j], 10, 64); err == nil {
				m[group+"."+names[j]] = v
			}
		}
		i++
	}
	return m
}
