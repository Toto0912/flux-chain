package stats

import (
	core "github.com/go-gost/core/observer/stats"
	"sync"
	"testing"
)

func TestAcknowledgePreservesConcurrentAdds(t *testing.T) {
	s := &Stats{}
	s.Add(core.KindInputBytes, 100)
	s.Add(core.KindOutputBytes, 30)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); s.Add(core.KindInputBytes, 1); s.Add(core.KindOutputBytes, 2) }()
	}
	s.AcknowledgeTraffic(100, 30)
	wg.Wait()
	if s.Get(core.KindInputBytes) != 20 || s.Get(core.KindOutputBytes) != 40 {
		t.Fatal("lost in-flight bytes")
	}
}
