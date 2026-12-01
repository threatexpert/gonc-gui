package tunengine

import (
	"context"
	"net"
	"net/netip"
	"testing"
	"testing/synctest"
	"time"

	"github.com/threatexpert/flowrelay"
	"github.com/threatexpert/flowrelay/core/adapter"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

type policyPipe struct {
	net.Conn
	port uint16
}

func (p policyPipe) ID() stack.TransportEndpointID {
	return stack.TransportEndpointID{
		LocalAddress: tcpip.AddrFrom4([4]byte{192, 0, 2, 53}), LocalPort: p.port,
		RemoteAddress: tcpip.AddrFrom4([4]byte{192, 0, 2, 1}), RemotePort: 45300,
	}
}

func (p policyPipe) ReadFrom(b []byte) (int, net.Addr, error) {
	n, err := p.Read(b)
	return n, p.RemoteAddr(), err
}

func (p policyPipe) WriteTo(b []byte, _ net.Addr) (int, error) { return p.Write(b) }

type policyOutbound struct {
	flowrelay.Outbound
	socket net.PacketConn
}

func (p policyOutbound) DialUDP(context.Context, netip.AddrPort, netip.AddrPort) (net.PacketConn, error) {
	return p.socket, nil
}

func TestVPNUDPIdlePolicy(t *testing.T) {
	for _, level := range []string{"warn", "debug"} {
		t.Run(level, func(t *testing.T) {
			raw := testConfig()
			raw.LogLevel = level
			cfg, _, err := raw.forwardingConfig()
			if err != nil {
				t.Fatal(err)
			}
			if _, ok := any(&cfg).(udpIdlePolicy); !ok {
				t.Skip("dependency predates per-port UDP idle timeouts")
			}
			forward := cfg.ServeUDP
			if forward == nil {
				forward = flowrelay.ForwardUDP
			}
			// Get the actual port policy from the session, then run the product's
			// forwarding handler on virtual time, separate from gVisor's workers.
			captured := make(chan context.Context, 1)
			cfg.ServeUDP = func(ctx context.Context, _ adapter.UDPConn, _ flowrelay.Outbound) error {
				captured <- context.WithoutCancel(ctx)
				return nil
			}
			cfg.Link = channel.New(8, 1400, "")
			session, err := flowrelay.Start(t.Context(), cfg)
			if err != nil {
				t.Fatal(err)
			}
			probe, probePeer := net.Pipe()
			session.HandleUDP(policyPipe{Conn: probe})
			ctx := <-captured
			session.Close()
			probePeer.Close()

			for _, tc := range []struct {
				port uint16
				want time.Duration
			}{{53, 15 * time.Second}, {443, time.Minute}} {
				synctest.Test(t, func(t *testing.T) {
					guest, peer := net.Pipe()
					defer peer.Close()
					up, remotePeer := net.Pipe()
					defer remotePeer.Close()
					// Bound the test even if forwarding forgets to expire.
					limit := time.AfterFunc(2*time.Minute, func() { remotePeer.Close() })
					defer limit.Stop()
					start := time.Now()
					err := forward(ctx, policyPipe{Conn: guest, port: tc.port}, policyOutbound{socket: policyPipe{Conn: up}})
					if elapsed := time.Since(start); err != nil || elapsed != tc.want {
						t.Fatalf("port %d ended after %v (%v), want normal expiry after %v", tc.port, elapsed, err, tc.want)
					}
				})
			}
		})
	}
}
