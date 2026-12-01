package tunengine

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/threatexpert/flowrelay/device"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

type testLink struct{ *channel.Endpoint }

func (testLink) Name() string { return "gonc-test" }
func memoryDevice(_ string, mtu uint32) (device.Device, error) {
	return testLink{channel.New(16, mtu, "")}, nil
}

func testConfig() Config { return Config{Device: "tun://test", Proxy: "socks5://127.0.0.1:1080"} }

func TestConfigModesAndDefaults(t *testing.T) {
	for _, deferred := range []bool{false, true} {
		for _, reject := range []bool{false, true} {
			raw := testConfig()
			raw.RejectIPv6 = reject
			if deferred {
				raw.DeferredTCP = &DeferredTCPConfig{}
			}
			c, err := raw.normalized()
			if err != nil {
				t.Fatal(err)
			}
			cfg, budget, err := c.forwardingConfig()
			if err != nil {
				t.Fatal(err)
			}
			if cfg.DeferredTCP == nil || cfg.DeferredTCP.Disabled == deferred || cfg.RejectIPv6 != reject || budget != 21*time.Second || c.Device != raw.Device || c.Proxy != raw.Proxy || c.MTU != 1400 || c.LogLevel != "warn" || cfg.OnError == nil {
				t.Fatalf("wrong settings: %+v / %+v, handshake %v", c, cfg, budget)
			}
			if deferred && (cfg.DeferredTCP.FailureCacheTTL != 30*time.Second || cfg.DeferredTCP.FailureCacheCapacity != 4096 || *raw.DeferredTCP != (DeferredTCPConfig{})) {
				t.Fatalf("invalid defaults or caller's config modified: %+v", cfg.DeferredTCP)
			}
		}
	}
}

func TestCustomAndInvalidConfig(t *testing.T) {
	raw := testConfig()
	raw.MTU, raw.LogLevel = 1500, "DEBUG"
	raw.DeferredTCP = &DeferredTCPConfig{ProxyHandshakeTimeout: time.Minute, FailureCacheTTL: 10 * time.Second, FailureCacheCapacity: 128}
	c, err := raw.normalized()
	if err != nil {
		t.Fatal(err)
	}
	relay, budget, err := c.forwardingConfig()
	if err != nil || c.MTU != 1500 || c.LogLevel != "debug" || relay.ServeTCP == nil || relay.ServeUDP == nil || budget != time.Minute || relay.DeferredTCP.FailureCacheTTL != 10*time.Second || relay.DeferredTCP.FailureCacheCapacity != 128 {
		t.Fatalf("settings lost: %+v, %v", relay, err)
	}
	ctrl := controller{open: func(string, uint32) (device.Device, error) { t.Fatal("opened TUN for invalid config"); return nil, nil }}
	for _, change := range []func(*Config){
		func(c *Config) { c.Device = " " }, func(c *Config) { c.Proxy = "" }, func(c *Config) { c.Proxy = "http://test:80" }, func(c *Config) { c.MTU = -1 }, func(c *Config) { c.MTU = 65536 }, func(c *Config) { c.LogLevel = "bad" },
		func(c *Config) { c.DeferredTCP = &DeferredTCPConfig{ProxyHandshakeTimeout: -1} }, func(c *Config) { c.DeferredTCP = &DeferredTCPConfig{FailureCacheTTL: -1} }, func(c *Config) { c.DeferredTCP = &DeferredTCPConfig{FailureCacheCapacity: -1} },
	} {
		cfg := testConfig()
		change(&cfg)
		if err := ctrl.Start(cfg); err == nil {
			t.Fatalf("accepted %+v", cfg)
		}
	}
}

func TestLifecycleErrorsAndRestart(t *testing.T) {
	failure := errors.New("cannot open device")
	c := controller{open: func(string, uint32) (device.Device, error) { return nil, failure }}
	if err := c.Start(testConfig()); !errors.Is(err, failure) {
		t.Fatal(err)
	}
	if err := c.UpdateProxy(testConfig().Proxy); !errors.Is(err, ErrNotRunning) {
		t.Fatal(err)
	}
	if err := c.Stop(); err != nil {
		t.Fatal(err)
	}
	c.open = memoryDevice
	if err := c.Start(testConfig()); err != nil {
		t.Fatal(err)
	}
	old := c.active
	if err := c.Stop(); err != nil {
		t.Fatal(err)
	}
	if err := c.Start(testConfig()); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	if err := old.UpdateProxy(testConfig().Proxy); !errors.Is(err, ErrNotRunning) {
		t.Fatal("old session still accepts changes", err)
	}
}

type reportingDevice struct {
	testLink
	failure chan error
}

func (d reportingDevice) LinkFailure() <-chan error { return d.failure }

func TestActiveRelayReportsDeviceFailure(t *testing.T) {
	d := reportingDevice{testLink{channel.New(16, 1400, "")}, make(chan error, 1)}
	c := controller{open: func(string, uint32) (device.Device, error) { return d, nil }}
	if err := c.Start(testConfig()); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	if c.active.LinkFailure() == nil {
		t.Skip("dependency predates device notifications")
	}
	want := errors.New("test driver stopped")
	d.failure <- want
	deadline := time.Now().Add(2 * time.Second)
	for !errors.Is(c.linkError(), want) {
		if time.Now().After(deadline) {
			t.Fatal("missing FlowRelay device failure")
		}
		time.Sleep(time.Millisecond)
	}
}

func TestLinkErrorBelongsToTheCurrentDevice(t *testing.T) {
	first := make(chan error, 1)
	current := make(chan error, 1)
	c := controller{active: &relaySession{failure: first}}
	if err := c.linkError(); err != nil {
		t.Fatal(err)
	}
	c.active = &relaySession{failure: current}
	first <- errors.New("previous device stopped")
	if err := c.linkError(); err != nil {
		t.Fatalf("stale device failure: %v", err)
	}
	want := errors.New("adapter removed")
	current <- want
	close(current)
	for range 2 {
		if !errors.Is(c.linkError(), want) {
			t.Fatal("current device failure not retained")
		}
	}
	normal := make(chan error)
	close(normal)
	c.active = &relaySession{failure: normal}
	if err := c.linkError(); err != nil {
		t.Fatalf("normal close: %v", err)
	}
}

func TestConcurrentStartsOnlyOpenOnce(t *testing.T) {
	opens := 0
	c := controller{open: func(name string, mtu uint32) (device.Device, error) { opens++; return memoryDevice(name, mtu) }}
	defer c.Stop()
	var wg sync.WaitGroup
	results := make(chan error, 20)
	for range cap(results) {
		wg.Go(func() { results <- c.Start(testConfig()) })
	}
	wg.Wait()
	close(results)
	success := 0
	for err := range results {
		if err == nil {
			success++
		} else if !errors.Is(err, ErrAlreadyRunning) {
			t.Fatal(err)
		}
	}
	if success != 1 || opens != 1 {
		t.Fatalf("successful starts=%d opens=%d", success, opens)
	}
}

func TestStopWaitsForStart(t *testing.T) {
	entered, release := make(chan struct{}), make(chan struct{})
	c := controller{open: func(name string, mtu uint32) (device.Device, error) {
		close(entered)
		<-release
		return memoryDevice(name, mtu)
	}}
	started, stopped := make(chan error, 1), make(chan error, 1)
	go func() { started <- c.Start(testConfig()) }()
	<-entered
	go func() { stopped <- c.Stop() }()
	select {
	case <-stopped:
		t.Fatal("stop ran during startup")
	default:
	}
	close(release)
	if err := <-started; err != nil {
		t.Fatal(err)
	}
	if err := <-stopped; err != nil {
		t.Fatal(err)
	}
	if c.active != nil {
		t.Fatal("stop retained session")
	}
}

func TestUpdateProxyValidation(t *testing.T) {
	c := controller{open: memoryDevice}
	if err := c.UpdateProxy(testConfig().Proxy); !errors.Is(err, ErrNotRunning) {
		t.Fatal(err)
	}
	if err := c.Start(testConfig()); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	for _, addr := range []string{"127.0.0.1:1080", "socks5://[::1]:1080", "socks5://user:p%40ss@localhost:1080"} {
		if err := c.UpdateProxy(addr); err != nil {
			t.Fatal(err)
		}
	}
	for _, addr := range []string{"", "socks5://", "socks5://a", "socks5://a:0", "socks5://a:65536", "socks5://:1080", "socks5://a:abc", "http://a:80", "direct://", "socks5://a:80/path", "socks5://a:80?x=y", "socks5://a:80#x", "socks5://u:secret@a:invalid", "socks5://a%zz:80"} {
		if err := c.UpdateProxy(addr); err == nil || strings.Contains(err.Error(), "secret") {
			t.Fatalf("expected sanitized validation error for %q", addr)
		}
	}
}

func TestUpdateProxyKeepsConfiguredHandshakeTimeout(t *testing.T) {
	stalled := func() string {
		t.Helper()
		l, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { l.Close() })
		go func() {
			conn, err := l.Accept()
			if err == nil {
				defer conn.Close()
				_, _ = io.Copy(io.Discard, conn)
			}
		}()
		return l.Addr().String()
	}
	cfg := testConfig()
	cfg.Proxy = stalled()
	cfg.LogLevel = "silent"
	cfg.DeferredTCP = &DeferredTCPConfig{ProxyHandshakeTimeout: 75 * time.Millisecond}
	c := controller{open: memoryDevice}
	if err := c.Start(cfg); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	for i := range 2 {
		if i == 1 {
			if err := c.UpdateProxy(stalled()); err != nil {
				t.Fatal(err)
			}
		}
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_, err := c.active.relay.DialTCP(ctx, stack.TransportEndpointID{LocalAddress: tcpip.AddrFrom4([4]byte{192, 0, 2, 1}), LocalPort: 80})
		parentErr := ctx.Err()
		cancel()
		if !errors.Is(err, context.DeadlineExceeded) || parentErr != nil {
			t.Fatalf("stage %d: expected handshake budget before parent timeout, dial %v, parent %v", i, err, parentErr)
		}
	}
}
