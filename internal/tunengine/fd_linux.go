//go:build linux

package tunengine

import (
	"context"
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"sync"

	"gonc-gui/internal/vpnfd"

	"github.com/xjasonlyu/tun2socks/v2/core"
	"github.com/xjasonlyu/tun2socks/v2/core/device"
	"github.com/xjasonlyu/tun2socks/v2/core/device/fdbased"
	"github.com/xjasonlyu/tun2socks/v2/log"
	"github.com/xjasonlyu/tun2socks/v2/proxy"
	"github.com/xjasonlyu/tun2socks/v2/tunnel"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// FDSession owns one VPN stack. The mobile service serializes starts and proxy
// changes for the process-wide tunnel, just as it does for its VPN interface.
type FDSession struct {
	link   device.Device
	stack  *stack.Stack
	cancel context.CancelFunc
	once   sync.Once
}

// StartWithBorrowedFD borrows fd until it returns. The caller keeps the original.
// Open the device explicitly: the legacy engine.Start API can fail after adopting
// an fd without telling the caller whether it can safely close that number.
func StartWithBorrowedFD(fd int, config Config) (*FDSession, error) {
	config.Device = "fd://" + strconv.Itoa(fd)
	key, err := config.key()
	if err != nil {
		return nil, err
	}
	level, err := log.ParseLevel(key.LogLevel)
	if err != nil {
		return nil, err
	}
	logger, err := log.NewLeveled(level)
	if err != nil {
		return nil, err
	}
	addr := key.Proxy
	if !strings.Contains(addr, "://") {
		addr = "socks5://" + addr
	}
	u, err := url.Parse(addr)
	if err != nil {
		return nil, fmt.Errorf("invalid proxy URL")
	}
	p, err := proxy.Parse(u)
	if err != nil {
		return nil, err
	}

	ctx, cancel := context.WithCancel(context.Background())
	s := &FDSession{cancel: cancel}
	started := false
	defer func() {
		if !started {
			s.Close()
		}
	}()
	t := tunnel.T()
	cfg := &core.Config{TransportHandler: t, RejectIPv6: key.RejectIPv6}
	if key.TCPDeferredHandshake {
		cfg.TransportHandler, err = tunnel.NewDeferredTCPHandlerWithConfig(ctx, t, proxy.TCPTimeouts{
			ProxyHandshakeTimeout: key.TCPProxyHandshakeTimeout,
		})
		if err != nil {
			return nil, err
		}
		cfg.DeferredTCP = &core.DeferredTCPConfig{
			Context: ctx, FailureCacheTTL: key.TCPFailureCacheTTL, FailureCacheCapacity: key.TCPFailureCacheCapacity,
		}
	}
	s.link, err = vpnfd.OpenDuplicate(fd, func(owned int) (device.Device, error) {
		return fdbased.Open(strconv.Itoa(owned), uint32(key.MTU), 0)
	})
	if err != nil {
		return nil, err
	}
	cfg.LinkEndpoint = s.link
	log.SetLogger(logger)
	t.SetProxy(p)
	s.stack, err = core.CreateStack(cfg)
	if err != nil {
		return nil, err
	}
	started = true
	return s, nil
}

func (s *FDSession) Close() {
	s.once.Do(func() {
		s.cancel()
		if s.stack != nil {
			// Stop readers first. Stack.Wait drains the NIC before it closes the
			// device, so the kernel cannot recycle its number during a write.
			s.link.Attach(nil)
			s.stack.Close()
			s.stack.Wait()
		} else if s.link != nil {
			// The device accepted the copy, but stack creation did not finish.
			s.link.Close()
		}
	})
}

func (s *FDSession) UpdateProxy(address string) error {
	p, err := newSOCKSProxy(address)
	if err == nil {
		tunnel.T().SetProxy(p)
	}
	return err
}
