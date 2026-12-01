package tunengine

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/threatexpert/flowrelay/device"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

type guestNetwork struct {
	guest           *stack.Stack
	ingress, egress *channel.Endpoint
	stopWire        context.CancelFunc
	wire            sync.WaitGroup
}

func deliver(p *stack.PacketBuffer, to *channel.Endpoint) {
	incoming := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: p.ToBuffer()})
	to.InjectInbound(p.NetworkProtocolNumber, incoming)
	incoming.DecRef()
	p.DecRef()
}

func newGuest(t *testing.T, endpoint string) *guestNetwork {
	t.Helper()
	n := &guestNetwork{ingress: channel.New(256, 1500, ""), egress: channel.New(256, 1500, "")}
	var err error
	shared.open = func(string, uint32) (device.Device, error) { return testLink{n.egress}, nil }
	err = Start(Config{Device: "tun://Gonc", Proxy: endpoint, DeferredTCP: &DeferredTCPConfig{}})

	if err != nil {
		t.Fatal(err)
	}
	n.guest = stack.New(stack.Options{NetworkProtocols: []stack.NetworkProtocolFactory{ipv4.NewProtocol}, TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol}})
	if err := n.guest.CreateNIC(1, n.ingress); err != nil {
		t.Fatal(err)
	}
	a := tcpip.AddrFrom4([4]byte{10, 0, 0, 2})
	if err := n.guest.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: a.WithPrefix()}, stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}
	n.guest.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})
	ctx, stop := context.WithCancel(context.Background())
	n.stopWire = stop
	pump := func(from, to *channel.Endpoint) {
		for {
			p := from.ReadContext(ctx)
			if p == nil {
				return
			}
			deliver(p, to)
		}
	}
	n.wire.Go(func() { pump(n.ingress, n.egress) })
	n.wire.Go(func() { pump(n.egress, n.ingress) })
	t.Cleanup(func() { stop(); n.wire.Wait(); Stop(); n.guest.Close(); n.guest.Wait() })
	return n
}

func (n *guestNetwork) dial(t *testing.T, stream bool) net.Conn {
	t.Helper()
	addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{192, 0, 2, 3}), Port: 443}
	if stream {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		c, err := gonet.DialContextTCP(ctx, n.guest, addr, ipv4.ProtocolNumber)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	c, err := gonet.DialUDP(n.guest, nil, &addr, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func marker(t *testing.T, c net.Conn, want byte) {
	t.Helper()
	c.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.Write([]byte{0}); err != nil {
		t.Fatal(err)
	}
	var b [1]byte
	if _, err := io.ReadFull(c, b[:]); err != nil || b[0] != want {
		t.Fatalf("proxy marker %q, want %q (err=%v)", b[0], want, err)
	}
}

func socksEndpoint(t *testing.T, marker byte) string {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		ln.Close()
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	var mu sync.Mutex
	clients := make(map[net.Conn]bool)
	closed := false
	t.Cleanup(func() {
		ln.Close()
		udp.Close()
		mu.Lock()
		closed = true
		for c := range clients {
			c.Close()
		}
		mu.Unlock()
		wg.Wait()
	})
	wg.Add(2)
	go func() {
		defer wg.Done()
		buf := make([]byte, 1024)
		for {
			n, addr, err := udp.ReadFrom(buf)
			if err != nil {
				return
			}
			if n < 11 {
				continue
			}
			buf[n-1] = marker
			udp.WriteTo(buf[:n], addr)
		}
	}()
	go func() {
		defer wg.Done()
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			mu.Lock()
			if closed {
				mu.Unlock()
				c.Close()
				return
			}
			clients[c] = true
			wg.Add(1)
			mu.Unlock()
			go func() {
				defer wg.Done()
				defer func() { c.Close(); mu.Lock(); delete(clients, c); mu.Unlock() }()
				c.SetDeadline(time.Now().Add(5 * time.Second))
				var greeting [2]byte
				if _, err := io.ReadFull(c, greeting[:]); err != nil {
					return
				}
				if _, err := io.ReadFull(c, make([]byte, int(greeting[1]))); err != nil {
					return
				}
				if _, err := c.Write([]byte{5, 0}); err != nil {
					return
				}
				var request [10]byte // Tests use IPv4 destinations.
				if _, err := io.ReadFull(c, request[:]); err != nil {
					return
				}
				if request[0] != 5 || request[3] != 1 {
					return
				}
				port := udp.LocalAddr().(*net.UDPAddr).Port
				if _, err := c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}); err != nil {
					return
				}
				if request[1] == 3 {
					io.Copy(io.Discard, c)
					return
				}
				var b [1]byte
				for {
					if _, err := io.ReadFull(c, b[:]); err != nil {
						return
					}
					if _, err := c.Write([]byte{marker}); err != nil {
						return
					}
				}
			}()
		}
	}()
	return "socks5://" + ln.Addr().String()
}

func TestUpdateProxySwitchesTCPAndUDPWithoutRestart(t *testing.T) {
	a, b := socksEndpoint(t, 'A'), socksEndpoint(t, 'B')
	orig := shared.open
	t.Cleanup(func() { shared.open = orig })
	n := newGuest(t, a)
	if !errors.Is(Start(Config{}), ErrAlreadyRunning) {
		t.Fatal("duplicate start")
	}
	oldTCP, oldUDP := n.dial(t, true), n.dial(t, false)
	marker(t, oldTCP, 'A')
	marker(t, oldUDP, 'A')
	if err := UpdateProxy(b); err != nil {
		t.Fatal(err)
	}
	marker(t, n.dial(t, true), 'B')
	marker(t, n.dial(t, false), 'B')
	marker(t, oldTCP, 'A')
	marker(t, oldUDP, 'A')
	if err := UpdateProxy("socks5://bad:0"); err == nil {
		t.Fatal("accepted invalid address")
	}
	marker(t, n.dial(t, true), 'B')
	marker(t, n.dial(t, false), 'B')
	Stop()
	Stop()
	if !errors.Is(UpdateProxy(a), ErrNotRunning) {
		t.Fatal("accepted update after stop")
	}
}
