package relay

import (
	"context"
	cchain "github.com/go-gost/core/chain"
	"github.com/go-gost/core/handler"
	clog "github.com/go-gost/core/logger"
	wire "github.com/go-gost/relay"
	xchain "github.com/go-gost/x/chain"
	xhop "github.com/go-gost/x/hop"
	xlog "github.com/go-gost/x/logger"
	xmd "github.com/go-gost/x/metadata"
	"net"
	"strconv"
	"testing"
	"time"
)

func TestIPv6DirectProbeReachesOnlyConfiguredEndpoint(t *testing.T) {
	for _, host := range []string{"::1", "0:0:0:0:0:0:0:1"} {
		for _, live := range []bool{false, true} {
			t.Run(host+strconv.FormatBool(live), func(t *testing.T) { checkDirectIPv6(t, host, live) })
		}
	}
}
func checkDirectIPv6(t *testing.T, host string, live bool) {
	good, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer good.Close()
	accepted := make(chan struct{}, 1)
	go func() {
		c, err := good.Accept()
		if err == nil {
			accepted <- struct{}{}
			c.Close()
		}
	}()
	closed, err := net.Listen("tcp6", "[::1]:0")
	if err != nil {
		t.Fatal(err)
	}
	port := closed.Addr().(*net.TCPAddr).Port
	defer closed.Close()
	received := make(chan struct{}, 1)
	if live {
		go func() {
			c, e := closed.Accept()
			if e == nil {
				received <- struct{}{}
				c.Close()
			}
		}()
	} else {
		closed.Close()
	}
	intended := net.JoinHostPort(host, strconv.Itoa(port))
	logger := xlog.Nop()
	clog.SetDefault(logger)
	router := xchain.NewRouter(cchain.LoggerRouterOption(logger))
	h := NewHandler(handler.LoggerOption(logger), handler.RouterOption(router)).(*relayHandler)
	hop := xhop.NewHop(xhop.LoggerOption(logger), xhop.NodeOption(cchain.NewNode("live", good.Addr().String()), cchain.NewNode("other", intended)))
	if closer, ok := hop.(interface{ Close() error }); ok {
		defer closer.Close()
	}
	h.Forward(hop)
	if err := h.Init(xmd.NewMetadata(map[string]any{"nodelay": true, "directProbe": true})); err != nil {
		t.Fatal(err)
	}
	defer h.Close()
	cli, srv := net.Pipe()
	defer cli.Close()
	_ = cli.SetDeadline(time.Now().Add(3 * time.Second))
	go func() { _ = h.Handle(context.Background(), srv) }()
	addr := &wire.AddrFeature{}
	if err := addr.ParseFrom(intended); err != nil {
		t.Fatal(err)
	}
	req := wire.Request{Version: wire.Version1, Cmd: wire.CmdConnect, Features: []wire.Feature{addr}}
	if _, err = req.WriteTo(cli); err != nil {
		t.Fatal(err)
	}
	response := wire.Response{}
	if _, err = response.ReadFrom(cli); err != nil {
		t.Fatal(err)
	}
	if (response.Status == wire.StatusOK) != live {
		t.Fatalf("unexpected status %v, live=%v", response.Status, live)
	}
	if live {
		select {
		case <-received:
		case <-time.After(time.Second):
			t.Fatal("missing intended connection")
		}
	}
	select {
	case <-accepted:
		t.Fatal("unrelated target received probe")
	case <-time.After(25 * time.Millisecond):
	}
}
