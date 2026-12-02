package socket

import (
	"github.com/go-gost/core/logger"
	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/servicestate"
	xlogger "github.com/go-gost/x/logger"
	"github.com/go-gost/x/registry"
	"net"
	"testing"
	"time"
)

func TestEqualChainIngressUpdatePreservesUDPSession(t *testing.T) {
	if logger.Default() == nil {
		logger.SetDefault(xlogger.NewLogger())
	}
	initial := config.Global()
	config.Set(&config.Config{})
	defer config.Set(initial)
	target, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer target.Close()
	go func() {
		var buf [64]byte
		for {
			_, peer, err := target.ReadFrom(buf[:])
			if err != nil {
				return
			}
			_, _ = target.WriteTo([]byte(peer.String()), peer)
		}
	}()
	tmp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := tmp.LocalAddr().String()
	tmp.Close()
	cfg := config.ServiceConfig{Name: "fc_190_udp", Addr: addr, Listener: &config.ListenerConfig{Type: "udp", Metadata: map[string]any{"keepalive": true, "ttl": "60s"}}, Handler: &config.HandlerConfig{Type: "udp"}, Forwarder: &config.ForwarderConfig{Nodes: []*config.ForwardNodeConfig{{Addr: target.LocalAddr().String()}}}}
	if err := servicestate.Change("create", []config.ServiceConfig{cfg}, nil, false); err != nil {
		t.Fatal(err)
	}
	defer registry.ServiceRegistry().Unregister(cfg.Name)
	listener := registry.ServiceRegistry().Get(cfg.Name)
	client, err := net.Dial("udp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	read := func() string {
		t.Helper()
		client.SetDeadline(time.Now().Add(time.Second))
		_, e := client.Write([]byte("test"))
		if e != nil {
			t.Fatal(e)
		}
		var buf [64]byte
		n, e := client.Read(buf[:])
		if e != nil {
			t.Fatal(e)
		}
		return string(buf[:n])
	}
	before := read()
	if peer := read(); peer != before {
		t.Fatalf("fixture did not establish a persistent UDP session: %s -> %s", before, peer)
	}
	next := config.CloneService(config.Global().Services[0])
	if err := servicestate.Change("update", []config.ServiceConfig{*next}, nil, false); err != nil {
		t.Fatal(err)
	}
	after := read()
	if registry.ServiceRegistry().Get(cfg.Name) != listener || before != after {
		t.Fatalf("listener or peer changed: %v %v", before, after)
	}
}
