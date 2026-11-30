package http2

import (
	"sync"
	"testing"
)

func TestConcurrentConnectionClose(t *testing.T) {

	c := &conn{closed: make(chan struct{})}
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

}
