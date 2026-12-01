package tunengine

import (
	"errors"
	"net"

	"github.com/threatexpert/flowrelay/socks5"
)

// UpdateProxy changes the outbound for subsequent flows. Existing connections,
// in-flight dials, the TUN and the session's failure cache are retained.
func UpdateProxy(address string) error { return shared.UpdateProxy(address) }

func (c *controller) UpdateProxy(address string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.active == nil {
		return ErrNotRunning
	}
	return c.active.UpdateProxy(address)
}

func (s *relaySession) UpdateProxy(address string) error {
	out, err := socks5.NewWithTimeouts(address, 0, s.handshake)
	if err != nil {
		return err
	}
	err = s.relay.SetOutbound(out)
	if errors.Is(err, net.ErrClosed) {
		return ErrNotRunning
	}
	return err
}
