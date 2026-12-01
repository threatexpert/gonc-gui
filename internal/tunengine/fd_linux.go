//go:build linux

package tunengine

import "github.com/threatexpert/flowrelay/device"

// FDSession owns one VPN forwarding session for the mobile service.
type FDSession = relaySession

// StartWithBorrowedFD borrows fd only during startup. The VPN service retains
// its original descriptor and closes it when the interface is released.
func StartWithBorrowedFD(fd int, config Config) (*FDSession, error) {
	return startSession(config, func(mtu uint32) (device.Device, error) { return device.OpenBorrowedFD(fd, mtu) })
}
