package relay

import (
	"testing"

	"github.com/go-gost/core/chain"
	xhop "github.com/go-gost/x/hop"
	xlogger "github.com/go-gost/x/logger"
	xmetadata "github.com/go-gost/x/metadata"
)

func TestUDPProbeDestinationsMatchOnlyConfiguredAddressesAndPorts(t *testing.T) {
	h := &relayHandler{}
	if err := h.parseMetadata(xmetadata.NewMetadata(map[string]any{
		"udpProbeTargets": []string{"[2001:0db8:0:0:0:0:0:1]:19302", "Example.COM:19876"},
	})); err != nil {
		t.Fatal(err)
	}
	for addr, want := range map[string]bool{
		"[2001:db8::1]:19302": true, "example.com:19876": true,
		"[2001:db8::2]:19302": false, "example.com:7070": false, "0.0.0.0:0": false,
	} {
		if got := h.md.udpProbeTargets[probeAddressKey(addr)]; got != want {
			t.Fatalf("%s: configured=%t, want %t", addr, got, want)
		}
	}
}

func TestIsDirectProbeTarget(t *testing.T) {
	hop := xhop.NewHop(
		xhop.LoggerOption(xlogger.Nop()),
		xhop.NodeOption(
			chain.NewNode("node_1", "10.0.0.1:8080"),
			chain.NewNode("node_2", "[2001:db8::1]:443"),
			chain.NewNode("node_3", "Example.TEST.:00443"),
			chain.NewNode("node_4", "[::ffff:127.0.0.1]:8443"),
		),
	)

	h := &relayHandler{hop: hop}
	if err := h.parseMetadata(xmetadata.NewMetadata(map[string]any{
		"nodelay":     true,
		"directProbe": true,
	})); err != nil {
		t.Fatal(err)
	}

	if h.isDirectProbeTarget("tcp", "0.0.0.0:0") {
		t.Fatal("sentinel address must use forward mode")
	}
	if !h.isDirectProbeTarget("tcp", "10.0.0.1:8080") {
		t.Fatal("configured TCP target should use direct connect for probe")
	}
	if !h.isDirectProbeTarget("tcp6", "[2001:db8::1]:443") {
		t.Fatal("configured IPv6 TCP target should use direct connect for probe")
	}
	if !h.isDirectProbeTarget("tcp6", "[2001:0db8:0:0:0:0:0:1]:443") {
		t.Fatal("equivalent IPv6 literal did not match configured endpoint")
	}
	if !h.isDirectProbeTarget("tcp", "example.test.:443") || h.isDirectProbeTarget("tcp", "example.test.:444") {
		t.Fatal("DNS name and numeric port must identify the configured endpoint")
	}
	if !h.isDirectProbeTarget("tcp", "127.0.0.1:8443") {
		t.Fatal("relay wire encoding may use IPv4 for a mapped IPv6 address")
	}
	if h.isDirectProbeTarget("udp", "10.0.0.1:8080") {
		t.Fatal("UDP traffic must remain in forward mode")
	}
	if h.isDirectProbeTarget("tcp", "10.0.0.9:8080") {
		t.Fatal("unconfigured address must not bypass forward mode")
	}

	hDisabled := &relayHandler{hop: hop}
	if err := hDisabled.parseMetadata(xmetadata.NewMetadata(map[string]any{"nodelay": true})); err != nil {
		t.Fatal(err)
	}
	if hDisabled.isDirectProbeTarget("tcp", "10.0.0.1:8080") {
		t.Fatal("directProbe disabled handler must stay in forward mode")
	}
}
