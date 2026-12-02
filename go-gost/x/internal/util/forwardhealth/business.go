package forwardhealth

import (
	"strings"
	"sync"
	"time"

	"github.com/go-gost/core/chain"
	"github.com/go-gost/core/hop"
)

// BusinessTarget belongs to one deployed exit handler. Replacing the service
// drops its observation, even if an old connection is still draining.
type BusinessTarget struct {
	mu      sync.Mutex
	address string
	at      time.Time
}

func TrackBusinessTarget(service string, h hop.Hop) *BusinessTarget {
	nodes, ok := h.(interface{ Nodes() []*chain.Node })
	if !strings.HasPrefix(service, "fcx_") || !ok || len(nodes.Nodes()) < 2 {
		return nil
	}
	return &BusinessTarget{}
}

func (b *BusinessTarget) Record(address string) {
	if b == nil {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.address, b.at = address, time.Now()
}

func (b *BusinessTarget) LastBusinessTarget() (string, time.Time) {
	if b == nil {
		return "", time.Time{}
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.address, b.at
}
