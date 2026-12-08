package dockerhost

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"time"
)

// probeTTL is how long a passed probe is trusted; a failed one is retried on the next spawn.
const probeTTL = 5 * time.Minute

// Send is how the probe sends one UDP datagram; tests replace it.
var Send = func(ctx context.Context, addr string) error {
	d := net.Dialer{Timeout: 2 * time.Second}
	c, err := d.DialContext(ctx, "udp", addr)
	if err != nil {
		return err
	}
	defer c.Close()
	_, err = c.Write([]byte{0})
	return err
}

// DialProbe sends one UDP datagram from this process to an address in each blocked range. The egress
// rule drops the runner user's packets on the way out, which the kernel reports to the sender at once
// as EPERM (a dropped TCP SYN would only time out, which can't be told from a silent host). No route
// (ENETUNREACH) or no IPv6 at all (EAFNOSUPPORT) is unreachable too. A datagram that leaves without an
// error means the rule is missing, so spawning must stop.
func DialProbe(blocked []string) func(ctx context.Context) error {
	var mu sync.Mutex
	var okUntil time.Time
	return func(ctx context.Context) error {
		mu.Lock()
		defer mu.Unlock()
		if time.Now().Before(okUntil) {
			return nil
		}
		if err := probe(ctx, blocked); err != nil {
			return err
		}
		okUntil = time.Now().Add(probeTTL)
		return nil
	}
}

func probe(ctx context.Context, blocked []string) error {
	var errs []error
	for _, cidr := range blocked {
		p, err := netip.ParsePrefix(cidr)
		if err != nil {
			errs = append(errs, fmt.Errorf("blocked range %q: %w", cidr, err))
			continue
		}
		// Port 9 (discard): never DNS, which the rule lets through.
		addr := net.JoinHostPort(p.Masked().Addr().Next().String(), "9")
		err = Send(ctx, addr)
		if err == nil {
			errs = append(errs, fmt.Errorf("%s: sent", addr))
		} else if !errors.Is(err, syscall.EPERM) && !errors.Is(err, syscall.ENETUNREACH) && !errors.Is(err, syscall.EAFNOSUPPORT) {
			errs = append(errs, fmt.Errorf("%s: %v", addr, err))
		}
	}
	if len(errs) > 0 {
		return fmt.Errorf("the runner user can reach the LAN or tailnet; the egress rule from gh-runner-manager-setup.sh is missing "+
			"(run sudo ./gh-runner-manager-setup.sh --check): %w", errors.Join(errs...))
	}
	return nil
}
