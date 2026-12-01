//go:build linux

package vpnfd

import (
	"errors"
	"testing"

	"golang.org/x/sys/unix"
)

func testPair(t *testing.T) [2]int {
	t.Helper()
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = unix.Close(pair[0]); _ = unix.Close(pair[1]) })
	return pair
}

func requireOpen(t *testing.T, fd int) {
	t.Helper()
	if _, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0); err != nil {
		t.Fatalf("fd %d: %v", fd, err)
	}
}

func requireClosed(t *testing.T, fd int) {
	t.Helper()
	if fd < 0 {
		t.Fatal("open did not receive a duplicate")
	}
	if _, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0); !errors.Is(err, unix.EBADF) {
		t.Fatalf("fd %d: expected EBADF, got %v", fd, err)
	}
}

func TestDuplicateUsesAvailableSlotAndTransfersOwnership(t *testing.T) {
	pair := testPair(t)
	// Determine the next free slot. The device should use ordinary kernel
	// allocation, including low numbers, and preserve the close-on-exec flag.
	slot, err := unix.Dup(pair[0])
	if err != nil {
		t.Fatal(err)
	}
	if err = unix.Close(slot); err != nil {
		t.Fatal(err)
	}
	fd, err := OpenDuplicate(pair[0], func(owned int) (int, error) { return owned, nil })
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(fd)
	if fd != slot || fd == pair[0] {
		t.Fatalf("duplicate=%d, kernel next available slot=%d, original=%d", fd, slot, pair[0])
	}
	flags, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0)
	if err != nil || flags&unix.FD_CLOEXEC == 0 {
		t.Fatalf("flags %d, err %v", flags, err)
	}
	if _, err = unix.Write(fd, []byte{42}); err != nil {
		t.Fatal(err)
	}
	var msg [1]byte
	n, err := unix.Read(pair[1], msg[:])
	if err != nil || n != 1 || msg[0] != 42 {
		t.Fatalf("read %v, %d bytes, error %v", msg, n, err)
	}
}

func TestFailedOpenClosesOnlyDuplicate(t *testing.T) {
	pair := testPair(t)
	sentinel := errors.New("open failed")
	for _, mode := range []string{"error", "panic"} {
		t.Run(mode, func(t *testing.T) {
			fd := -1
			open := func(owned int) (int, error) {
				fd = owned
				if mode == "panic" {
					panic(sentinel)
				}
				return 0, sentinel
			}
			if mode == "panic" {
				func() {
					defer func() {
						if got := recover(); got != sentinel {
							t.Fatalf("panic was %v", got)
						}
					}()
					_, _ = OpenDuplicate(pair[0], open)
				}()
			} else if _, err := OpenDuplicate(pair[0], open); err != sentinel {
				t.Fatalf("open error: %v", err)
			}
			requireClosed(t, fd)
			requireOpen(t, pair[0])
		})
	}
}

func TestInvalidBorrowSkipsOpen(t *testing.T) {
	_, err := OpenDuplicate(-1, func(int) (int, error) { t.Fatal("called open on invalid descriptor"); return 0, nil })
	if !errors.Is(err, unix.EBADF) {
		t.Fatal(err)
	}
}

func TestConcurrentOwnersRemainIndependent(t *testing.T) {
	pair := testPair(t)
	const count = 8
	type result struct {
		fd  int
		err error
	}
	results := make(chan result, count)
	for i := 0; i < count; i++ {
		go func() {
			fd, err := OpenDuplicate(pair[0], func(owned int) (int, error) { return owned, nil })
			results <- result{fd, err}
		}()
	}
	all := make([]int, 0, count)
	for i := 0; i < count; i++ {
		r := <-results
		if r.err != nil {
			t.Fatal(r.err)
		}
		all = append(all, r.fd)
	}
	for _, fd := range all {
		requireOpen(t, fd)
		if err := unix.Close(fd); err != nil {
			t.Fatal(err)
		}
	}
	requireOpen(t, pair[0])
}
