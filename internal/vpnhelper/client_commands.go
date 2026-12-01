//go:build windows || linux || darwin

package vpnhelper

import "gonc-gui/internal/winvpn"

func (c *Client) call(req request) (response, error) {
	return c.callWithTrace(req, nil)
}

func (c *Client) callWithTrace(req request, trace func(string)) (response, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.callLocked(req, trace)
}

func (c *Client) callLocked(req request, trace func(string)) (response, error) {
	if err := c.enc.Encode(req); err != nil {
		return response{}, err
	}
	return readResponse(c.dec, trace)
}

// Route transitions synchronously check the current device before replacing it.
func (c *Client) LinkError() error {
	if c.conn == nil {
		return winvpn.LinkError()
	}
	_, err := c.call(request{Op: OpLinkStatus})
	return err
}

// PollLinkError skips a sample if the helper is already servicing a command.
func (c *Client) PollLinkError() error {
	if c.conn == nil {
		return winvpn.LinkError()
	}
	if !c.mu.TryLock() {
		return nil
	}
	defer c.mu.Unlock()
	_, err := c.callLocked(request{Op: OpLinkStatus}, nil)
	return err
}
