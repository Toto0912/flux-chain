package config

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"testing"
)

func TestIndependentSnapshotsAndAtomicFailure(t *testing.T) {
	c := &Config{Services: []*ServiceConfig{{Name: "fixture", Metadata: map[string]any{"tags": []string{"old"}}}}}
	Set(c)
	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 60; j++ {
				OnUpdate(func(c *Config) error { c.Services[0].Metadata["value"] = j; return nil })
				copy := Global()
				copy.Services[0].Metadata["tags"].([]string)[0] = "local"
				if err := copy.Write(io.Discard, "json"); err != nil {
					t.Error(err)
				}
			}
		}()
	}
	wg.Wait()
	if got := Global().Services[0].Metadata["tags"].([]string)[0]; got != "old" {
		t.Fatal(got)
	}
	path := filepath.Join(t.TempDir(), "gost.json")
	if err := Save(path, "json"); err != nil {
		t.Fatal(err)
	}
	before, _ := os.ReadFile(path)
	if err := AtomicWrite(path, func(w io.Writer) error { w.Write([]byte("partial")); return errors.New("disk full") }); err == nil {
		t.Fatal("write unexpectedly succeeded")
	}
	after, _ := os.ReadFile(path)
	info, _ := os.Stat(path)
	if string(before) != string(after) || runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
		t.Fatal("previous file changed")
	}
}
