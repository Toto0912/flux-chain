package h2

import (
	"io"
	"sync"
	"sync/atomic"
	"testing"
)

type countedEnd struct{ closes atomic.Int32 }

func (c *countedEnd) Read([]byte) (int, error)    { return 0, io.EOF }
func (c *countedEnd) Write(p []byte) (int, error) { return len(p), nil }
func (c *countedEnd) Close() error                { c.closes.Add(1); return nil }

func TestConcurrentConnectionClose(t *testing.T) {
	r, w := &countedEnd{}, &countedEnd{}
	c := &conn{closed: make(chan struct{}), r: r, w: w}
	start := make(chan struct{})
	var done sync.WaitGroup
	for i := 0; i < 32; i++ {
		done.Add(1)
		go func() {
			defer done.Done()
			<-start
			if err := c.Close(); err != nil {
				t.Error(err)
			}
		}()
	}
	close(start)
	done.Wait()
	select {
	case <-c.closed:
	default:
		t.Fatal("not released")
	}
	if r.closes.Load() != 1 || w.closes.Load() != 1 {
		t.Fatal("repeated substream close")
	}
}
