//go:build android

package mobilegonc

import (
	"fmt"
	"strings"
	"sync"

	"gonc-gui/internal/tunengine"
)

var (
	flowRelayMu      sync.Mutex
	flowRelaySession *tunengine.FDSession
)

// StartFlowRelay borrows the caller's fd and starts a VPN with the default policy.
func StartFlowRelay(fd int, proxyURL string, deviceName string, mtu int, logLevel string) error {
	return StartFlowRelayWithBorrowedFd(fd, proxyURL, deviceName, mtu, logLevel, false, false)
}

// StartFlowRelayWithPolicy starts a VPN with the caller's fd and selected policies.
func StartFlowRelayWithPolicy(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) error {
	return StartFlowRelayWithBorrowedFd(fd, proxyURL, deviceName, mtu, logLevel, deferredTCP, rejectIPv6)
}

// StartFlowRelayWithBorrowedFd starts FlowRelay on a borrowed VpnService fd using a SOCKS5 endpoint.
// Keep its ParcelFileDescriptor open through this call. After a successful
// start the engine owns a separate close-on-exec descriptor.
func StartFlowRelayWithBorrowedFd(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) error {
	return StartFlowRelayWithListener(fd, proxyURL, deviceName, mtu, logLevel, deferredTCP, rejectIPv6, nil)
}

// StartFlowRelayWithListener borrows the fd and reports terminal device errors until the session closes.
func StartFlowRelayWithListener(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool, listener FlowRelayListener) (err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("panic starting FlowRelay: %v", r)
		}
	}()
	if fd < 0 || strings.TrimSpace(proxyURL) == "" {
		return fmt.Errorf("a valid TUN fd and proxy URL are required")
	}
	if mtu <= 0 {
		mtu = 1400
	}
	flowRelayMu.Lock()
	defer flowRelayMu.Unlock()
	if flowRelaySession != nil {
		flowRelaySession.Close()
		flowRelaySession = nil
	}
	config := flowRelayConfig(deviceName, proxyURL, mtu, logLevel, deferredTCP, rejectIPv6)
	flowRelaySession, err = tunengine.StartWithBorrowedFD(fd, config)
	if err == nil && listener != nil {
		if failures := flowRelaySession.LinkFailure(); failures != nil {
			go func() {
				if cause, ok := <-failures; ok && cause != nil {
					listener.LinkFailed(cause.Error())
				}
			}()
		}
	}
	return err
}

// StopFlowRelay releases the engine's private descriptor.
func StopFlowRelay() {
	_ = StopFlowRelayWithError()
}

func StopFlowRelayWithError() error {
	flowRelayMu.Lock()
	defer flowRelayMu.Unlock()
	if flowRelaySession != nil {
		flowRelaySession.Close()
		flowRelaySession = nil
	}
	return nil
}

// UpdateFlowRelayProxy changes only future proxy dials.
func UpdateFlowRelayProxy(endpoint string) error {
	flowRelayMu.Lock()
	defer flowRelayMu.Unlock()
	if flowRelaySession == nil {
		return tunengine.ErrNotRunning
	}
	return flowRelaySession.UpdateProxy(endpoint)
}
