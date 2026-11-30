package socket

import (
	"errors"
	"net"
	"os"
	"testing"
	"time"

	"github.com/go-gost/core/logger"
	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/servicestate"
	xlogger "github.com/go-gost/x/logger"
	"github.com/go-gost/x/registry"
	xservice "github.com/go-gost/x/service"
)

func TestManagedUpdatePreservesListenerAndStatistics(t *testing.T) {
	logger.SetDefault(xlogger.NewLogger())
	cwd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Chdir(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer os.Chdir(cwd)
	config.Set(&config.Config{})
	protocols := []string{"tcp", "udp"}
	configs := make([]config.ServiceConfig, 0, len(protocols))
	for _, proto := range protocols {
		name := "830_12_8_" + proto
		configs = append(configs, config.ServiceConfig{Name: name, Addr: "127.0.0.1:0", Handler: &config.HandlerConfig{Type: proto}, Listener: &config.ListenerConfig{Type: proto}})
		defer registry.ServiceRegistry().Unregister(name)
	}
	if err := createServices(createServicesRequest{Data: configs}); err != nil {
		t.Fatal(err)
	}
	// Removing a definition must fail before touching either live listener.
	bad := append([]config.ServiceConfig(nil), configs...)
	bad[1].Limiter = "missing-definition"
	if err := updateServices(updateServicesRequest{Data: bad}); !errors.Is(err, servicestate.ErrLimiterMissing) || errors.Is(err, servicestate.ErrMissing) {
		t.Fatalf("unexpected missing-limiter result: %v", err)
	}
	type statusReader interface{ Status() *xservice.Status }
	previous := make([]statusReader, len(configs))
	for i, cfg := range configs {
		previous[i] = registry.ServiceRegistry().Get(cfg.Name).(statusReader)
	}
	if err := updateServices(updateServicesRequest{Data: configs}); err != nil {
		t.Fatal(err)
	}
	for i, cfg := range configs {
		current := registry.ServiceRegistry().Get(cfg.Name).(statusReader)
		if previous[i].Status().Stats() == nil || current.Status().Stats() == nil {
			t.Fatal("missing default statistics")
		}
		if previous[i] != current || previous[i].Status().Stats() != current.Status().Stats() {
			t.Fatalf("%s changed listener or counters", protocols[i])
		}
	}
}

func TestIdenticalRetryKeepsUDPSessionAndRepairsMissingListener(t *testing.T) {
	logger.SetDefault(xlogger.NewLogger())
	cwd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err = os.Chdir(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	defer os.Chdir(cwd)
	config.Set(&config.Config{})
	backend, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()
	port, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := port.LocalAddr().String()
	port.Close()
	const name = "543_1_0_udp"
	sc := config.ServiceConfig{Name: name, Addr: addr, Handler: &config.HandlerConfig{Type: "udp"}, Listener: &config.ListenerConfig{Type: "udp", Metadata: map[string]any{"keepalive": true}}, Forwarder: &config.ForwarderConfig{Nodes: []*config.ForwardNodeConfig{{Name: "echo", Addr: backend.LocalAddr().String()}}}}
	if err = createServices(createServicesRequest{Data: []config.ServiceConfig{sc}}); err != nil {
		t.Fatal(err)
	}
	defer registry.ServiceRegistry().Unregister(name)
	client, err := net.Dial("udp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	exchange := func(payload string) string {
		t.Helper()
		backend.SetDeadline(time.Now().Add(3 * time.Second))
		client.SetDeadline(time.Now().Add(3 * time.Second))
		if _, err := client.Write([]byte(payload)); err != nil {
			t.Fatal(err)
		}
		packet := make([]byte, 32)
		n, peer, err := backend.ReadFrom(packet)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = backend.WriteTo(packet[:n], peer); err != nil {
			t.Fatal(err)
		}
		n, err = client.Read(packet)
		if err != nil || string(packet[:n]) != payload {
			t.Fatalf("reply %q %v", packet[:n], err)
		}
		return peer.String()
	}
	first := exchange("before")
	original := registry.ServiceRegistry().Get(name)
	apply := func() error { return updateServices(updateServicesRequest{Data: []config.ServiceConfig{sc}}) }
	if err = apply(); err != nil {
		t.Fatal(err)
	}
	if registry.ServiceRegistry().Get(name) != original || exchange("after") != first {
		t.Fatal("identical configuration replaced UDP session")
	}
	if err = os.Remove("gost.json"); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir("gost.json", 0700); err != nil {
		t.Fatal(err)
	}
	if err = apply(); err == nil {
		t.Fatal("unwritable persistence destination reported success")
	}
	if registry.ServiceRegistry().Get(name) != original || exchange("save-error") != first {
		t.Fatal("save failure stopped running session")
	}
	if err = os.Remove("gost.json"); err != nil {
		t.Fatal(err)
	}
	registry.ServiceRegistry().Unregister(name)
	if err = apply(); err != nil {
		t.Fatal(err)
	}
	if registry.ServiceRegistry().Get(name) == nil || registry.ServiceRegistry().Get(name) == original {
		t.Fatal("missing listener was not rebuilt")
	}
	exchange("repaired")
}
