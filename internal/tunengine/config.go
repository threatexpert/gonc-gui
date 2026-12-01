// Package tunengine manages gonc's embedded FlowRelay forwarding sessions.
// Platform packages own the system routes, DNS and VPN permission lifecycle.
package tunengine

import (
	"context"
	"errors"
	"log"
	"net"
	"strings"
	"time"

	"github.com/threatexpert/flowrelay"
	"github.com/threatexpert/flowrelay/core"
	"github.com/threatexpert/flowrelay/core/adapter"
	"github.com/threatexpert/flowrelay/socks5"
)

const (
	DefaultProxyHandshakeTimeout = socks5.DefaultHandshakeTimeout
	DefaultFailureCacheTTL       = 30 * time.Second
	DefaultFailureCacheCapacity  = 4096
)

// DeferredTCPConfig enables remote-first TCP handshakes. Zero values select
// the shared defaults. Connecting to the proxy has a separate five-second limit.
type DeferredTCPConfig struct {
	ProxyHandshakeTimeout time.Duration
	FailureCacheTTL       time.Duration
	FailureCacheCapacity  int
}

type Config struct {
	Device      string
	Proxy       string
	MTU         int
	LogLevel    string
	DeferredTCP *DeferredTCPConfig
	RejectIPv6  bool
}

func (c Config) normalized() (Config, error) {
	if strings.TrimSpace(c.Proxy) == "" {
		return c, errors.New("tunengine: proxy is required")
	}
	if c.MTU < 0 || c.MTU > 65535 {
		return c, errors.New("tunengine: MTU must be between 0 and 65535")
	}
	if c.MTU == 0 {
		c.MTU = 1400
	}
	c.LogLevel = strings.ToLower(strings.TrimSpace(c.LogLevel))
	switch c.LogLevel {
	case "":
		c.LogLevel = "warn"
	case "debug", "info", "warn", "error", "dpanic", "panic", "fatal", "silent":
	default:
		return c, errors.New("tunengine: invalid log level")
	}
	if c.DeferredTCP != nil {
		d := *c.DeferredTCP
		if d.ProxyHandshakeTimeout < 0 || d.FailureCacheTTL < 0 || d.FailureCacheCapacity < 0 {
			return c, errors.New("tunengine: deferred TCP settings must not be negative")
		}
		if d.ProxyHandshakeTimeout == 0 {
			d.ProxyHandshakeTimeout = DefaultProxyHandshakeTimeout
		}
		if d.FailureCacheTTL == 0 {
			d.FailureCacheTTL = DefaultFailureCacheTTL
		}
		if d.FailureCacheCapacity == 0 {
			d.FailureCacheCapacity = DefaultFailureCacheCapacity
		}
		c.DeferredTCP = &d
	}
	return c, nil
}

// FlowRelay v1.0.0 predates the per-port idle policy.
type udpIdlePolicy interface {
	SetUDPIdleTimeout(port uint16, idle time.Duration) error
}

func (c Config) forwardingConfig() (flowrelay.Config, time.Duration, error) {
	cfg := flowrelay.Config{RejectIPv6: c.RejectIPv6}
	if policy, ok := any(&cfg).(udpIdlePolicy); ok {
		if err := policy.SetUDPIdleTimeout(53, 15*time.Second); err != nil {
			return cfg, 0, err
		}
	}
	budget := DefaultProxyHandshakeTimeout
	if d := c.DeferredTCP; d != nil {
		budget = d.ProxyHandshakeTimeout
		cfg.DeferredTCP = &core.DeferredTCPConfig{FailureCacheTTL: d.FailureCacheTTL, FailureCacheCapacity: d.FailureCacheCapacity}
	} else {
		// The legacy mobile binding explicitly requests an early handshake.
		cfg.DeferredTCP = &core.DeferredTCPConfig{Disabled: true}
	}
	switch c.LogLevel {
	case "debug", "info":
		cfg.ServeTCP = func(ctx context.Context, guest adapter.TCPConn, remote net.Conn) error {
			log.Printf("[FlowRelay TCP] %s -> %s", guest.RemoteAddr(), guest.LocalAddr())
			return flowrelay.RelayTCP(ctx, guest, remote)
		}
		cfg.ServeUDP = func(ctx context.Context, guest adapter.UDPConn, out flowrelay.Outbound) error {
			log.Printf("[FlowRelay UDP] %s -> %s", guest.RemoteAddr(), guest.LocalAddr())
			return flowrelay.ForwardUDP(ctx, guest, out)
		}
		cfg.OnError = func(err error) {
			if !errors.Is(err, net.ErrClosed) && !errors.Is(err, context.Canceled) {
				log.Printf("[FlowRelay] %v", err)
			}
		}
	case "warn":
		warnings := &flowWarnings{window: 10 * time.Second, logf: log.Printf}
		cfg.OnError = warnings.report
	}
	var err error
	cfg.Outbound, err = socks5.NewWithTimeouts(c.Proxy, 0, budget)
	return cfg, budget, err
}
