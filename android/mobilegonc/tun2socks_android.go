//go:build android

package mobilegonc

import (
	"fmt"
	"strings"
	"sync"

	"gonc-gui/internal/tunengine"
)

var (
	tun2socksMu sync.Mutex
	tunSession  *tunengine.FDSession
)

// StartTun2Socks borrows the caller's fd and starts a VPN with the default policy.
func StartTun2Socks(fd int, proxyURL string, deviceName string, mtu int, logLevel string) error {
	return StartTun2SocksWithBorrowedFd(fd, proxyURL, deviceName, mtu, logLevel, false, false)
}

// StartTun2SocksWithPolicy retains the original mobile binding and caller ownership.
func StartTun2SocksWithPolicy(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) error {
	return StartTun2SocksWithBorrowedFd(fd, proxyURL, deviceName, mtu, logLevel, deferredTCP, rejectIPv6)
}

// StartTun2SocksWithBorrowedFd takes a synchronous loan of a VpnService fd.
// Keep its ParcelFileDescriptor open through this call. After a successful
// start the engine owns a separate close-on-exec descriptor.
func StartTun2SocksWithBorrowedFd(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) (err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("panic starting tun2socks: %v", r)
		}
	}()
	if fd < 0 || strings.TrimSpace(proxyURL) == "" {
		return fmt.Errorf("a valid TUN fd and proxy URL are required")
	}
	if mtu <= 0 {
		mtu = 1400
	}
	tun2socksMu.Lock()
	defer tun2socksMu.Unlock()
	if tunSession != nil {
		tunSession.Close()
		tunSession = nil
	}
	config := tun2SocksConfig(deviceName, proxyURL, mtu, logLevel, deferredTCP, rejectIPv6)
	tunSession, err = tunengine.StartWithBorrowedFD(fd, config)
	return err
}

// StopTun2Socks releases the engine's private descriptor.
func StopTun2Socks() {
	_ = StopTun2SocksWithError()
}

func StopTun2SocksWithError() error {
	tun2socksMu.Lock()
	defer tun2socksMu.Unlock()
	if tunSession != nil {
		tunSession.Close()
		tunSession = nil
	}
	return nil
}

// UpdateTun2SocksProxy changes only future proxy dials.
func UpdateTun2SocksProxy(endpoint string) error {
	tun2socksMu.Lock()
	defer tun2socksMu.Unlock()
	if tunSession == nil {
		return tunengine.ErrNotRunning
	}
	return tunSession.UpdateProxy(endpoint)
}
