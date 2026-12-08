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

// Dial is how the probe connects; tests replace it.
var Dial = func(ctx context.Context, network, addr string) (net.Conn, error) {
	d := net.Dialer{Timeout: 2 * time.Second}
	return d.DialContext(ctx, network, addr)
}

// DialProbe connects from this process to one address in each blocked range. The egress rule drops
// the runner user's packets on the way out, which the kernel reports to the caller at once as EPERM;
// a route-less IPv6 range fails with ENETUNREACH, also unreachable. Anything else (an answer, a
// refusal from a real host, a timeout) means packets left the PC, so spawning must stop.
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
		addr := net.JoinHostPort(p.Masked().Addr().Next().String(), "9")
		conn, err := Dial(ctx, "tcp", addr)
		if conn != nil {
			conn.Close()
		}
		if err == nil {
			errs = append(errs, fmt.Errorf("%s answered", addr))
		} else if !errors.Is(err, syscall.EPERM) && !errors.Is(err, syscall.ENETUNREACH) {
			errs = append(errs, fmt.Errorf("%s: %v", addr, err))
		}
	}
	if len(errs) > 0 {
		return fmt.Errorf("the runner user can reach the LAN or tailnet; the egress rule from setup.sh is missing "+
			"(run sudo ./setup.sh --check): %w", errors.Join(errs...))
	}
	return nil
}
