package mobilegonc

import "gonc-gui/internal/tunengine"

// StartFlowRelay uses the shared tunengine defaults.
func flowRelayConfig(device, proxyURL string, mtu int, logLevel string, deferredTCP, rejectIPv6 bool) tunengine.Config {
	config := tunengine.Config{
		Device: device, Proxy: proxyURL, MTU: mtu, LogLevel: logLevel,
		RejectIPv6: rejectIPv6,
	}
	if deferredTCP {
		config.DeferredTCP = &tunengine.DeferredTCPConfig{}
	}
	return config
}
