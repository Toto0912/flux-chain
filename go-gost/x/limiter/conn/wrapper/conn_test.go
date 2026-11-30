package wrapper

import (
	"net"
	"sync"
	"sync/atomic"
	"testing"
)

type countedPermits struct{ total atomic.Int32 }

func (c *countedPermits) Allow(n int) bool { c.total.Add(int32(n)); return true }
func (c *countedPermits) Limit() int       { return 1 }
func TestCloseReleasesOnePermit(t *testing.T) {
	left, right := net.Pipe()
	defer right.Close()
	permits := new(countedPermits)
	conn := WrapConn(permits, left)
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); conn.Close() }()
	}
	wg.Wait()
	if permits.total.Load() != -1 {
		t.Fatal(permits.total.Load())
	}
}
