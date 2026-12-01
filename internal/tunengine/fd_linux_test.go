package tunengine

import (
	"bytes"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

// A datagram written to one end is one IP packet read by the real TUN endpoint.
func fdSocketpair(t *testing.T) [2]int {
	t.Helper()
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		t.Fatal(err)
	}
	return pair
}

func fdRead(t *testing.T, fd int) []byte {
	t.Helper()
	poll := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN}}
	deadline := time.Now().Add(3 * time.Second)
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			t.Fatal("timed out waiting for a datagram")
		}
		n, err := unix.Poll(poll, int(remaining.Milliseconds())+1)
		if err == unix.EINTR {
			continue
		}
		if err != nil || n != 1 || poll[0].Revents&unix.POLLIN == 0 {
			t.Fatalf("poll: count=%d events=%#x error=%v", n, poll[0].Revents, err)
		}
		buf := make([]byte, 1500)
		n, err = unix.Read(fd, buf)
		if err != nil {
			t.Fatal(err)
		}
		return buf[:n]
	}
}

func fdWrite(t *testing.T, fd int, b []byte) {
	t.Helper()
	if n, err := unix.Write(fd, b); err != nil || n != len(b) {
		t.Fatalf("datagram write %d/%d: %v", n, len(b), err)
	}
}

func fdPing(t *testing.T, fd int) {
	t.Helper()
	src := tcpip.AddrFrom4([4]byte{10, 0, 0, 2})
	dst := tcpip.AddrFrom4([4]byte{198, 51, 100, 17})
	payload := []byte("gonc-fd")
	packet := make([]byte, header.IPv4MinimumSize+header.ICMPv4MinimumSize+len(payload))
	h := header.IPv4(packet)
	h.Encode(&header.IPv4Fields{TotalLength: uint16(len(packet)), TTL: 64, Protocol: uint8(header.ICMPv4ProtocolNumber), SrcAddr: src, DstAddr: dst})
	h.SetChecksum(^h.CalculateChecksum())
	echo := header.ICMPv4(packet[header.IPv4MinimumSize:])
	echo.SetType(header.ICMPv4Echo)
	echo.SetIdent(42)
	echo.SetSequence(7)
	copy(echo[header.ICMPv4MinimumSize:], payload)
	echo.SetChecksum(^checksum.Checksum(echo, 0))
	fdWrite(t, fd, packet)
	reply := fdRead(t, fd)
	if len(reply) < header.IPv4MinimumSize || reply[0]>>4 != 4 {
		t.Fatalf("unexpected IPv4 echo packet: %x", reply)
	}
	ip := header.IPv4(reply)
	offset := int(ip.HeaderLength())
	if offset < header.IPv4MinimumSize || len(reply) < offset+header.ICMPv4MinimumSize || ip.Protocol() != uint8(header.ICMPv4ProtocolNumber) || ip.SourceAddress() != dst || ip.DestinationAddress() != src {
		t.Fatalf("invalid IPv4 echo packet: %x", reply)
	}
	result := header.ICMPv4(reply[offset:])
	if result.Type() != header.ICMPv4EchoReply || result.Code() != 0 || checksum.Checksum(result, 0) != 0xffff || !bytes.Equal(result[4:], echo[4:]) {
		t.Fatalf("invalid ICMP echo reply: %x", result)
	}
}

func fdCheckIPv6Rejection(t *testing.T, fd int) {
	t.Helper()
	src := tcpip.AddrFrom16(netip.MustParseAddr("fd00::2").As16())
	dst := tcpip.AddrFrom16(netip.MustParseAddr("2001:db8::10").As16())
	packet := make([]byte, header.IPv6MinimumSize+header.UDPMinimumSize)
	header.IPv6(packet).Encode(&header.IPv6Fields{PayloadLength: header.UDPMinimumSize, TransportProtocol: header.UDPProtocolNumber, HopLimit: 64, SrcAddr: src, DstAddr: dst})
	udp := header.UDP(packet[header.IPv6MinimumSize:])
	udp.Encode(&header.UDPFields{SrcPort: 49152, DstPort: 443, Length: header.UDPMinimumSize})
	udp.SetChecksum(^checksum.Checksum(udp, header.PseudoHeaderChecksum(header.UDPProtocolNumber, src, dst, header.UDPMinimumSize)))
	fdWrite(t, fd, packet)
	reply := fdRead(t, fd)
	if len(reply) < header.IPv6MinimumSize+header.ICMPv6MinimumSize || reply[0]>>4 != 6 {
		t.Fatalf("unexpected rejection packet: %x", reply)
	}
	ip := header.IPv6(reply)
	icmp := header.ICMPv6(reply[header.IPv6MinimumSize:])
	proto, ok := ip.TryParseTransportProtocol()
	if !ok || proto != header.ICMPv6ProtocolNumber || ip.SourceAddress() != dst || ip.DestinationAddress() != src || icmp.Type() != header.ICMPv6DstUnreachable || icmp.Code() != header.ICMPv6Prohibited || !bytes.Equal(icmp[header.ICMPv6MinimumSize:], packet) {
		t.Fatalf("wrong IPv6 policy reply: %x", reply)
	}
}

func TestBorrowedFDSessionLifecycle(t *testing.T) {
	tun := fdSocketpair(t)
	defer unix.Close(tun[1])
	original := tun[0]
	defer func() {
		if original >= 0 {
			unix.Close(original)
		}
	}()
	cfg := Config{MTU: 1400, Proxy: "socks5://127.0.0.1:1", RejectIPv6: true, DeferredTCP: &DeferredTCPConfig{}}
	session, err := StartWithBorrowedFD(original, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()
	fdPing(t, tun[1])
	fdCheckIPv6Rejection(t, tun[1])
	if err := session.UpdateProxy("socks5://127.0.0.1:2"); err != nil {
		t.Fatal(err)
	}
	if err := session.UpdateProxy("http://127.0.0.1:2"); err == nil {
		t.Fatal("accepted unsupported proxy")
	}
	session.Close()
	fdWrite(t, tun[1], []byte("after stop"))
	if got := fdRead(t, original); string(got) != "after stop" {
		t.Fatalf("original after stop: %q", got)
	}
	restarted, err := StartWithBorrowedFD(original, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer restarted.Close()

	// Force a different socket into Java's old descriptor number while the new
	// session is running. Both old and current sessions must use only their copies.
	other := fdSocketpair(t)
	defer unix.Close(other[0])
	defer unix.Close(other[1])
	if err := unix.Close(original); err != nil {
		t.Fatal(err)
	}
	original = -1
	reused, err := unix.FcntlInt(uintptr(other[0]), unix.F_DUPFD_CLOEXEC, tun[0])
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(reused)
	if reused != tun[0] {
		t.Fatalf("could not reuse fd %d, got %d", tun[0], reused)
	}
	session.Close()
	fdPing(t, tun[1])
	restarted.Close()
	restarted.Close()
	// No reference to the old socket may remain after the caller and both
	// sessions close it. A leaked duplicate would accept this datagram.
	if _, err := unix.Write(tun[1], []byte("old socket")); err != unix.ECONNREFUSED {
		t.Fatalf("old TUN peer after close: got %v, want ECONNREFUSED", err)
	}
	fdWrite(t, other[1], []byte("new owner"))
	if got := fdRead(t, reused); string(got) != "new owner" {
		t.Fatalf("replacement after repeated stop: %q", got)
	}
}
