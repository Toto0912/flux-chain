package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoadConfigRejectsInvalidProtocolFlags(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	for _, test := range []struct {
		data  string
		valid bool
	}{
		{`{"addr":"localhost:6365","secret":"fixture","http":0,"tls":1}`, true},
		{`{"addr":"localhost:6365","secret":"fixture","socks":2}`, false},
		{`{"addr":"localhost:6365","secret":"fixture","tls":-1}`, false}} {
		if err := os.WriteFile(path, []byte(test.data), 0600); err != nil {
			t.Fatal(err)
		}
		_, err := LoadConfig(path)
		if (err == nil) != test.valid {
			t.Fatal(test.data, err)
		}
	}
}
