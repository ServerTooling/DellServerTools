package provision

import (
	"context"
	"fmt"
	"strconv"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/config"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/guest"
	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// PVE is the Proxmox backend: runners are linked (or full) clones of a template container, isolated by
// the cluster firewall's egress group.
type PVE struct{ *pve.Host }

// Isolate checks the datacenter firewall is on and the runners' egress group says what the config says.
func (b *PVE) Isolate(ctx context.Context, n config.Network) error {
	on, err := b.ClusterFirewallEnabled(ctx)
	if err != nil {
		return err
	}
	if !on {
		return ErrFirewallOff
	}
	return b.EnsureEgressGroup(ctx, pve.EgressRules(n.Blocked, n.Allow))
}

func (b *PVE) Prepare(ctx context.Context, pool string) error { return b.EnsurePool(ctx, pool) }

func (b *PVE) Create(ctx context.Context, id int, s guest.Spec) error {
	template, err := strconv.Atoi(s.Template)
	if err != nil {
		return fmt.Errorf("template %q is not a container ID", s.Template)
	}
	cctx, cancel := context.WithTimeout(ctx, cloneTimeout)
	err = b.Exec(cctx, pve.LXCClone(template, id, s.Name, s.ResourcePool, s.Storage, s.Full))
	timedOut := cctx.Err() == context.DeadlineExceeded
	cancel()
	if timedOut {
		return fmt.Errorf("pct clone %d of template %d did not finish within %s and was stopped; check for a "+
			"leftover CT %d (pct unlock %d && pct destroy %d): %w", id, template, cloneTimeout, id, id, id, err)
	}
	return err
}

func (b *PVE) Configure(ctx context.Context, id int, s guest.Spec) error {
	return b.Exec(ctx, pve.LXCSet(id, pve.LXCSpec{Cores: s.Cores, MemoryMB: s.MemoryMB, Tags: s.Tags,
		Bridge: s.Bridge, VLAN: s.VLAN, Nameservers: s.Nameservers, Description: s.Description, CacheDir: s.CacheDir}))
}

// Boot grows the disk to the pool's size, attaches the egress firewall group and starts the container.
func (b *PVE) Boot(ctx context.Context, id int, s guest.Spec) error {
	if s.DiskGB > 0 {
		err := b.Exec(ctx, pve.LXCResize(id, s.DiskGB))
		if err != nil && !pve.ResizeNotNeeded(err) {
			return err
		}
	}
	if s.Isolate {
		for _, c := range pve.GuestFirewallCmds(b.Node, id) {
			if err := b.Exec(ctx, c); err != nil {
				return err
			}
		}
	}
	return b.Exec(ctx, pve.LXCStart(id))
}
