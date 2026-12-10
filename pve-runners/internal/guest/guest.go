// Package guest is what the autoscaler, cleanup, the shared cache and log shipping need from a runner
// host. The same logic drives Proxmox containers (pve.Host) and the rootless Docker containers of the
// GitHub runner manager on a Linux PC (dockerhost.Host); each keeps its own safety checks.
package guest

import (
	"context"

	"github.com/ServerTooling/DellServerTools/pve-runners/internal/pve"
)

// Guest is one runner container: its ID, name, state, tags (where runner state lives) and usage.
type Guest = pve.Guest

// Host runs and inspects the runner guests one host owns. Every destructive call checks ownership
// itself, so a caller can never reach a guest the tool didn't make.
type Host interface {
	// Runners lists the guests this tool owns on the host.
	Runners(ctx context.Context) ([]Guest, error)
	// Destroy stops (if needed) and removes an owned guest; one that is already gone is no error.
	Destroy(ctx context.Context, id int) error
	// DestroyGuest destroys g only while its ID still holds that same guest (same created tag): a caller
	// acting on a list must not take a new runner that has since been made under the same ID.
	DestroyGuest(ctx context.Context, g Guest) error
	// SetTags replaces a guest's tags; SetLabel also replaces its notes.
	SetTags(ctx context.Context, id int, tags []string) error
	SetLabel(ctx context.Context, id int, tags []string, notes string) error
	// RunnerUnitState is what systemd says about the guest's gh-runner unit (active, inactive, ...);
	// RunnerPhase how far its runner has got (pve.PhaseStarting, PhaseRegistered, PhaseBusy).
	RunnerUnitState(ctx context.Context, id int) (string, error)
	RunnerPhase(ctx context.Context, id int) (string, error)
	// GuestExec and GuestOutput run a command inside a guest.
	GuestExec(ctx context.Context, id int, argv ...string) error
	GuestOutput(ctx context.Context, id int, argv ...string) ([]byte, error)
	// Push copies a host file into a guest with the given mode, owned by root.
	Push(ctx context.Context, id int, src, dst, perms string) error
	// FreeMemoryMB is the memory the host could give a new runner; NextFreeID the lowest unused ID.
	FreeMemoryMB(ctx context.Context) (int, error)
	NextFreeID(ctx context.Context) (int, error)
	// Output and Exec run a command on the host itself (du, find, journalctl).
	Output(ctx context.Context, c pve.Cmd) ([]byte, error)
	Exec(ctx context.Context, c pve.Cmd) error
}

// Spec is what a new runner guest is made with. Template names what it is made from: a Proxmox
// template container's ID, or a local Docker image.
type Spec struct {
	Template    string
	Name        string
	Cores       int
	MemoryMB    int
	DiskGB      int
	Tags        []string
	Description string
	// CacheDir is a host folder mounted at pve.CacheMount (pool cache: true).
	CacheDir    string
	Nameservers []string
	// Proxmox only: resource pool, storage, full instead of linked clone, network bridge and VLAN, and
	// whether the guest gets the egress firewall group.
	ResourcePool string
	Storage      string
	Full         bool
	Bridge       string
	VLAN         int
	Isolate      bool
}
