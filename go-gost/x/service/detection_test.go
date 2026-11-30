package service

import (
	"io"
	"net"
	"testing"
	"time"
)

func TestFragmentedPrefixAndOrdinaryBytes(t *testing.T) {
	previous := protocolFlags.Load()
	defer protocolFlags.Store(previous)
	SetProtocolBlock(1, 0, 0)
	for _, test := range []struct {
		first, rest string
		blocked     bool
	}{{"G", "ET /", true}, {"G", "eneric", false}} {
		left, right := net.Pipe()
		go func() {
			defer right.Close()
			right.Write([]byte(test.first))
			time.Sleep(10 * time.Millisecond)
			right.Write([]byte(test.rest))
		}()
		wrapped := wrapConnPDetection(left)
		data, err := io.ReadAll(wrapped)
		wrapped.Close()
		if test.blocked {
			if err == nil || len(data) != 0 {
				t.Fatal("fragmented HTTP prefix was accepted")
			}
		} else if err != nil || string(data) != test.first+test.rest {
			t.Fatalf("ordinary stream changed: %q %v", data, err)
		}
	}
}

func TestCallerDeadlineRemainsEffectiveDuringAndAfterDetection(t *testing.T) {
	previous := protocolFlags.Load()
	defer protocolFlags.Store(previous)
	SetProtocolBlock(1, 0, 0)
	for _, prefix := range []string{"G", "x"} {
		left, right := net.Pipe()
		conn := wrapConnPDetection(left)
		done := make(chan struct{})
		go func() { defer close(done); right.Write([]byte(prefix)) }()
		if err := conn.SetReadDeadline(time.Now().Add(70 * time.Millisecond)); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, 2)
		if prefix == "x" {
			n, err := conn.Read(buf)
			if n != 1 || err != nil {
				t.Fatalf("valid input %d %v", n, err)
			}
		}
		if n, err := conn.Read(buf); err == nil || n != 0 {
			t.Fatalf("deadline not honored %d %v", n, err)
		}
		if prefix == "G" {
			conn.SetReadDeadline(time.Time{})
			if n, err := conn.Read(buf); err == nil || n != 0 {
				t.Fatal("incomplete prefix must remain rejected")
			}
		}
		conn.Close()
		right.Close()
		<-done
	}
}

type failingDeadlineConn struct {
	net.Conn
	failRead bool
	applied  time.Time
}

func (f *failingDeadlineConn) SetReadDeadline(t time.Time) error {
	if f.failRead {
		return io.ErrClosedPipe
	}
	f.applied = t
	return f.Conn.SetReadDeadline(t)
}
func TestDeadlineStateRecordsOnlySuccessfulChanges(t *testing.T) {
	left, right := net.Pipe()
	defer left.Close()
	defer right.Close()
	f := &failingDeadlineConn{Conn: left, failRead: true}
	c := &detectConn{Conn: f}
	early := time.Now().Add(time.Second)
	late := early.Add(time.Minute)
	if c.SetReadDeadline(early) == nil || !c.deadline.IsZero() {
		t.Fatal("recorded a rejected deadline")
	}
	f.failRead = false
	if c.SetReadDeadline(early) != nil || c.setProbeDeadline(late) != nil || !f.applied.Equal(early) {
		t.Fatal("earlier caller deadline lost")
	}
	f.failRead = true
	if c.setProbeDeadline(time.Time{}) == nil || !c.probeDeadline.Equal(late) {
		t.Fatal("recorded a rejected clear")
	}
	if c.SetDeadline(late) == nil || !c.deadline.Equal(early) {
		t.Fatal("failed read update incorrectly committed")
	}
}
