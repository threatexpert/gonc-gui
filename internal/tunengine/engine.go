package tunengine

import (
	"context"
	"errors"
	"strings"
	"sync"
	"time"

	"github.com/threatexpert/flowrelay"
	"github.com/threatexpert/flowrelay/device"
)

var (
	ErrAlreadyRunning = errors.New("tunengine: engine is already running")
	ErrNotRunning     = errors.New("tunengine: engine is not running")
)

type relaySession struct {
	relay     *flowrelay.Session
	handshake time.Duration
	failure   <-chan error
	linkErr   error // latched under controller.mu for the current named device
}

func startSession(config Config, open func(uint32) (device.Device, error)) (*relaySession, error) {
	config, err := config.normalized()
	if err != nil {
		return nil, err
	}
	cfg, budget, err := config.forwardingConfig()
	if err != nil {
		return nil, err
	}
	link, err := open(uint32(config.MTU))
	if err != nil {
		return nil, err
	}
	cfg.Link = link
	// The opener owns the link until Start succeeds, including if a device
	// or protocol callback panics during initialization.
	adopted := false
	defer func() {
		if !adopted {
			link.Close()
		}
	}()
	s, err := flowrelay.Start(context.Background(), cfg)
	if err != nil {
		return nil, err
	}
	adopted = true
	session := &relaySession{relay: s, handshake: budget}
	if source, ok := any(s).(interface{ LinkFailure() <-chan error }); ok {
		session.failure = source.LinkFailure()
	}
	return session, nil
}

func (s *relaySession) Close() { s.relay.Close() }

// LinkFailure reports an unexpected device stop. Older relay releases have no
// health notification. Each borrowed-FD session owns its own channel.
func (s *relaySession) LinkFailure() <-chan error {
	return s.failure
}

// LinkError returns the first terminal failure of the active named device.
func LinkError() error {
	return shared.linkError()
}

func (c *controller) linkError() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.active
	if s == nil {
		return nil
	}
	if s.linkErr == nil {
		select {
		case s.linkErr = <-s.LinkFailure():
		default:
		}
	}
	return s.linkErr
}

type controller struct {
	mu     sync.Mutex
	active *relaySession
	open   func(string, uint32) (device.Device, error)
}

var shared = controller{open: device.Open}

// Start starts the process-wide named TUN. Stop before applying a new policy.
func Start(config Config) error { return shared.Start(config) }

func (c *controller) Start(config Config) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.active != nil {
		return ErrAlreadyRunning
	}
	if strings.TrimSpace(config.Device) == "" {
		return errors.New("tunengine: device is required")
	}
	s, err := startSession(config, func(mtu uint32) (device.Device, error) { return c.open(config.Device, mtu) })
	if err == nil {
		c.active = s
	}
	return err
}

// Stop waits for device I/O and flows to finish; repeated calls are safe.
func Stop() error { return shared.Stop() }

func (c *controller) Stop() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.active != nil {
		c.active.Close()
		c.active = nil
	}
	return nil
}
