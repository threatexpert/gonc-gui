//go:build !android

package mobilegonc

import "fmt"

func StartFlowRelay(fd int, proxyURL string, deviceName string, mtu int, logLevel string) error {
	return fmt.Errorf("the mobile VPN binding requires Android")
}

func StartFlowRelayWithPolicy(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) error {
	return fmt.Errorf("the mobile VPN binding requires Android")
}

func StartFlowRelayWithBorrowedFd(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool) error {
	return StartFlowRelayWithPolicy(fd, proxyURL, deviceName, mtu, logLevel, deferredTCP, rejectIPv6)
}

func StartFlowRelayWithListener(fd int, proxyURL string, deviceName string, mtu int, logLevel string, deferredTCP bool, rejectIPv6 bool, listener FlowRelayListener) error {
	return StartFlowRelayWithBorrowedFd(fd, proxyURL, deviceName, mtu, logLevel, deferredTCP, rejectIPv6)
}

func StopFlowRelay() {}

func StopFlowRelayWithError() error { return nil }

func UpdateFlowRelayProxy(endpoint string) error {
	return fmt.Errorf("the mobile VPN binding requires Android")
}
