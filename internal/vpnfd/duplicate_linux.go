//go:build linux

// Package vpnfd handles the handoff from a borrowed Linux or Android TUN fd
// to an independently owned device.
package vpnfd

import (
	"fmt"

	"golang.org/x/sys/unix"
)

// OpenDuplicate borrows fd for the duration of the call. The owner must keep
// it open until the call returns. open takes ownership of the new descriptor
// only when it returns successfully. If open fails or panics it must leave
// the descriptor open for OpenDuplicate to release.
func OpenDuplicate[T any](fd int, open func(int) (T, error)) (T, error) {
	owned, err := unix.FcntlInt(uintptr(fd), unix.F_DUPFD_CLOEXEC, 0)
	if err != nil {
		var zero T
		return zero, fmt.Errorf("duplicate VPN fd: %w", err)
	}

	adopted := false
	defer func() {
		if !adopted {
			_ = unix.Close(owned)
		}
	}()
	device, err := open(owned)
	adopted = err == nil
	return device, err
}
